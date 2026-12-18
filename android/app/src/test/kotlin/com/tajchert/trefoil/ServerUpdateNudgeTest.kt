package com.tajchert.trefoil

import android.content.Context
import android.os.Looper
import androidx.lifecycle.viewModelScope
import com.tajchert.trefoil.core.model.AccessTokenType
import com.tajchert.trefoil.core.model.ConnectionAttempt
import com.tajchert.trefoil.core.model.ConnectionPhase
import com.tajchert.trefoil.core.model.MachineProbe
import com.tajchert.trefoil.core.model.SavedEnvironment
import com.tajchert.trefoil.core.model.SshHostKey
import com.tajchert.trefoil.core.model.SshProfile
import com.tajchert.trefoil.security.EnvironmentStore
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/**
 * The reconnect nudges a server update sends while T3 Code restarts (one a second): silent attempts that leave the
 * connection notice, busy state and attempt alone, never prompt and never deselect the machine. Loopback fixtures only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class ServerUpdateNudgeTest {
    private class MemoryStore(@Volatile var saved: List<SavedEnvironment>) : EnvironmentStore {
        override var lastKnown: List<SavedEnvironment>? = null
        override fun read() = synchronized(this) { saved.also { lastKnown = it } }
        override fun readHostKeys(): List<SshHostKey> = emptyList()
        override fun writeHostKeys(keys: List<SshHostKey>) = Unit
        override fun write(environments: List<SavedEnvironment>) = synchronized(this) { saved = environments; lastKnown = environments }
        override fun <T> locked(block: () -> T): T = synchronized(this) { block() }
    }

    /** Accepts and closes every connection at once: the machine is down while its server restarts. */
    private class RestartingServer : AutoCloseable {
        private val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        val port get() = socket.localPort
        val accepted = AtomicInteger()
        init {
            thread(isDaemon = true) {
                while (!socket.isClosed) {
                    val client: Socket = try { socket.accept() } catch (_: Exception) { break }
                    accepted.incrementAndGet(); runCatching { client.close() }
                }
            }
        }
        override fun close() { socket.close() }
    }

    private val servers = mutableListOf<RestartingServer>()
    private lateinit var model: TrefoilViewModel
    private val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("trefoil.ui", Context.MODE_PRIVATE)

    @After fun tearDown() {
        if (::model.isInitialized) model.viewModelScope.cancel()
        servers.forEach { it.close() }
    }

    private fun server() = RestartingServer().also { servers += it }

    private fun start(environment: SavedEnvironment) {
        prefs.edit().remove("lastEnvironmentId").commit()
        model = TrefoilViewModel(RuntimeEnvironment.getApplication(), MemoryStore(listOf(environment)))
        // Were anything to probe the machine, it would find it unreachable (the case where a quiet attempt deselects).
        model.machineProbe = { _, _ -> MachineProbe.Unreachable }
        awaitTrue { model.environments.value == listOf(environment) }
        model.resume()
        // The machine whose server is updating, as selected when the update started.
        TrefoilViewModel::class.java.getDeclaredField("selectedEnvironment").apply { isAccessible = true }.set(model, environment)
    }

    private fun nudge(environmentId: String): ReconnectNudge =
        TrefoilViewModel::class.java.getDeclaredMethod("nudgeReconnectForUpdate", String::class.java).apply { isAccessible = true }.invoke(model, environmentId) as ReconnectNudge

    private fun selected(): SavedEnvironment? =
        TrefoilViewModel::class.java.getDeclaredField("selectedEnvironment").apply { isAccessible = true }.get(model) as SavedEnvironment?

    private fun awaitTrue(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 30_000
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "Condition not met in time" }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    private class Seen {
        val notices = CopyOnWriteArrayList<String?>()
        val attempts = CopyOnWriteArrayList<ConnectionAttempt>()
        val working = CopyOnWriteArrayList<Boolean>()
    }

    /** Every value the UI-facing flows take from here on. */
    private fun watch(): Seen {
        val seen = Seen()
        model.viewModelScope.launch { model.notice.collect { seen.notices += it } }
        model.viewModelScope.launch { model.connectionAttempt.collect { seen.attempts += it } }
        model.viewModelScope.launch { model.working.collect { seen.working += it } }
        shadowOf(Looper.getMainLooper()).idle()
        return seen
    }

    /** Nudges like [ServerUpdateController] does while the server is down, until [attempts] connects reached it. */
    private fun nudgeWhileDown(environmentId: String, server: RestartingServer, attempts: Int): List<ReconnectNudge> {
        val results = mutableListOf<ReconnectNudge>()
        val deadline = System.currentTimeMillis() + 60_000
        while (server.accepted.get() < attempts) {
            check(System.currentTimeMillis() < deadline) { "Nudges never reached the machine" }
            results += nudge(environmentId)
            repeat(5) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }
        }
        // Let the last attempt settle.
        awaitTrue { TrefoilViewModel::class.java.getDeclaredField("connectionJob").apply { isAccessible = true }.get(model).let { it == null || !(it as kotlinx.coroutines.Job).isActive } }
        return results
    }

    @Test(timeout = 120_000) fun failingNudgesNeverToggleTheConnectionNoticeOrBusyState() {
        val down = server()
        val alpha = SavedEnvironment("alpha", "Alpha", "https://127.0.0.1:${down.port}", "alpha-token", tokenType = AccessTokenType.Bearer)
        start(alpha)
        val seen = watch()
        val results = nudgeWhileDown("alpha", down, attempts = 4)

        assertTrue("Nudges started connects", ReconnectNudge.Started in results)
        assertTrue("Several attempts reached the machine", down.accepted.get() >= 4)
        assertTrue("No notice ever shown: ${seen.notices}", seen.notices.all { it == null })
        assertTrue("No Testing or Failed attempt ever shown: ${seen.attempts}", seen.attempts.all { it == ConnectionAttempt() })
        assertTrue("Never busy: ${seen.working}", seen.working.all { !it })
        assertNull(model.notice.value)
        assertFalse(model.working.value)
    }

    @Test(timeout = 120_000) fun failingNudgesNeverDeselectTheMachine() {
        val down = server()
        val alpha = SavedEnvironment("alpha", "Alpha", "https://127.0.0.1:${down.port}", "alpha-token", tokenType = AccessTokenType.Bearer)
        start(alpha)
        nudgeWhileDown("alpha", down, attempts = 3)

        assertEquals("The updating machine stays selected", "alpha", selected()?.id)
        assertEquals("alpha", model.state.value.environment?.id)
        // And so the next nudge still reaches it.
        val before = down.accepted.get()
        assertEquals(ReconnectNudge.Started, nudge("alpha"))
        awaitTrue { down.accepted.get() > before }
    }

    @Test(timeout = 120_000) fun sshNudgesNeverPromptForALoginOrHostKey() {
        val down = server()
        val alpha = SavedEnvironment("alpha", "Alpha", "", "alpha-token", tokenType = AccessTokenType.Bearer,
            ssh = SshProfile("127.0.0.1", down.port, "fixture", "SHA256:fixture", "ssh-ed25519", password = "fixture-password"))
        start(alpha)
        val seen = watch()
        nudgeWhileDown("alpha", down, attempts = 3)

        assertNull(model.sshLogin.value)
        assertNull(model.sshHostKey.value)
        assertTrue("No notice ever shown: ${seen.notices}", seen.notices.all { it == null })
        assertTrue("No attempt state shown: ${seen.attempts}", seen.attempts.none { it.phase == ConnectionPhase.Testing || it.phase == ConnectionPhase.Failed })
        assertEquals("alpha", selected()?.id)
    }

    @Test(timeout = 120_000) fun aUserConnectStillShowsItsProgressAndFailure() {
        val down = server()
        val alpha = SavedEnvironment("alpha", "Alpha", "https://127.0.0.1:${down.port}", "alpha-token", tokenType = AccessTokenType.Bearer)
        start(alpha)
        val seen = watch()
        model.reconnect()
        awaitTrue { model.connectionAttempt.value.phase == ConnectionPhase.Failed && !model.working.value }
        assertTrue(seen.attempts.any { it.phase == ConnectionPhase.Testing })
        assertTrue(seen.working.any { it })
        assertTrue(model.notice.value != null)
    }
}
