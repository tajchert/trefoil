package com.tajchert.trefoil

import android.content.Context
import android.os.Looper
import androidx.lifecycle.viewModelScope
import com.tajchert.trefoil.core.model.AccessTokenType
import com.tajchert.trefoil.core.model.ConnectionAttempt
import com.tajchert.trefoil.core.model.ConnectionPhase
import com.tajchert.trefoil.core.model.EnvironmentRoute
import com.tajchert.trefoil.core.model.RouteKind
import com.tajchert.trefoil.core.model.RouteSource
import com.tajchert.trefoil.core.model.MachineProbe
import com.tajchert.trefoil.core.model.SavedEnvironment
import com.tajchert.trefoil.core.model.SshHostKey
import com.tajchert.trefoil.core.model.SshProfile
import com.tajchert.trefoil.core.model.ConnectionStatus
import com.tajchert.trefoil.core.model.Project
import com.tajchert.trefoil.core.model.ThreadAction
import com.tajchert.trefoil.core.model.ThreadSummary
import com.tajchert.trefoil.core.model.ThreadTarget
import com.tajchert.trefoil.core.session.CachedShell
import com.tajchert.trefoil.core.session.CachedOlderSettled
import com.tajchert.trefoil.core.session.CachedShellCursor
import com.tajchert.trefoil.core.session.ShellCacheSequencer
import com.tajchert.trefoil.core.session.ShellCacheStore
import com.tajchert.trefoil.core.session.ShellCacheTicket
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.ConcurrentHashMap
import com.tajchert.trefoil.security.EnvironmentStore
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.time.Duration
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** The cold-start connect of the last-used machine, against loopback fixtures only (no real machines). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class ColdStartConnectTest {
    private class MemoryStore(@Volatile var saved: List<SavedEnvironment>) : EnvironmentStore {
        override var lastKnown: List<SavedEnvironment>? = null
        override fun read() = synchronized(this) { saved.also { lastKnown = it } }
        override fun readHostKeys(): List<SshHostKey> = emptyList()
        override fun writeHostKeys(keys: List<SshHostKey>) = Unit
        override fun write(environments: List<SavedEnvironment>) = synchronized(this) { saved = environments; lastKnown = environments }
        override fun <T> locked(block: () -> T): T = synchronized(this) { block() }
    }

    /** The encrypted shell cache, in memory. */
    private class MemoryShellCache(vararg initial: CachedShell) : ShellCacheStore {
        private val sequencer = ShellCacheSequencer()
        val entries = ConcurrentHashMap(initial.associateBy { it.environmentId })
        val reads = CopyOnWriteArrayList<String>()
        /** When set, reads wait for it: a stalled file or Keystore call. */
        @Volatile var readGate: CompletableDeferred<Unit>? = null
        override fun ticket(environmentId: String) = sequencer.ticket(environmentId)
        override fun valid(environmentId: String, ticket: ShellCacheTicket) = sequencer.valid(environmentId, ticket)
        override suspend fun read(environmentId: String): CachedShell? { reads += environmentId; readGate?.await(); return entries[environmentId] }
        override suspend fun write(shell: CachedShell, ticket: ShellCacheTicket): Boolean = synchronized(this) {
            if (!sequencer.mayCommit(shell.environmentId, ticket)) return false
            entries[shell.environmentId] = shell; sequencer.committed(shell.environmentId, ticket); true
        }
        override suspend fun delete(environmentId: String) = synchronized(this) { sequencer.invalidate(environmentId); entries.remove(environmentId); Unit }
        override suspend fun retainOnly(environmentIds: Set<String>) = synchronized(this) { sequencer.invalidateAllExcept(environmentIds); entries.keys.retainAll(environmentIds); Unit }
    }

    private fun cached(id: String) = CachedShell(id, listOf(Project("p", "Project")),
        listOf(ThreadSummary("t1", "p", "First"), ThreadSummary("t2", "p", "Second")), CachedShellCursor("1.0.0", null, 9, System.currentTimeMillis()), 1)

    /** Accepts connections and never answers until [dropAll] closes them, which fails the client's TLS handshake. */
    private inner class HangingServer : AutoCloseable {
        private val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        private val clients = CopyOnWriteArrayList<Socket>()
        val port get() = socket.localPort
        val accepted = AtomicInteger()
        @Volatile private var refusing = false
        init {
            servers += this
            thread(isDaemon = true) {
                while (!socket.isClosed) {
                    val client = try { socket.accept() } catch (_: Exception) { break }
                    clients += client; accepted.incrementAndGet()
                    if (refusing) runCatching { client.close() }
                }
            }
        }
        fun dropAll() = clients.forEach { runCatching { it.close() } }
        /** Closes every connection, now and from here on: the machine is down. */
        fun refuse() { refusing = true; dropAll() }
        override fun close() { dropAll(); socket.close() }
    }

    /**
     * Plain HTTP on loopback (allowed by the URL policy): answers the descriptor as [environmentId] and every other path
     * (the session check) with [sessionStatus] and [sessionBody]. One request per connection.
     */
    private inner class AnsweringServer(private val environmentId: String, private val sessionStatus: Int, private val sessionBody: String = """{"error":"unauthorized"}""") : AutoCloseable {
        private val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        val paths = CopyOnWriteArrayList<String>()
        val url get() = "http://127.0.0.1:${socket.localPort}"
        init {
            closeables += this
            thread(isDaemon = true) {
                while (!socket.isClosed) {
                    val client = try { socket.accept() } catch (_: Exception) { break }
                    thread(isDaemon = true) {
                        runCatching {
                            client.use {
                                val reader = it.getInputStream().bufferedReader()
                                val path = reader.readLine().orEmpty().split(' ').getOrElse(1) { "" }
                                while (reader.readLine().orEmpty().isNotEmpty()) Unit
                                paths += path
                                val (status, body) = if (path == "/.well-known/t3/environment") 200 to """{"environmentId":"$environmentId","orchestrationProtocolVersion":2}"""
                                    else sessionStatus to sessionBody
                                val bytes = body.encodeToByteArray()
                                it.getOutputStream().apply {
                                    write("HTTP/1.1 $status X\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".encodeToByteArray())
                                    write(bytes); flush()
                                }
                            }
                        }
                    }
                }
            }
        }
        override fun close() { socket.close() }
    }
    private val closeables = mutableListOf<AutoCloseable>()

    /** A whole host over plain loopback HTTP, up to a live shell; [requests] are the paths asked, in order. */
    private inner class LiveServer(private val environmentId: String) : AutoCloseable {
        private val server = MockWebServer()
        val requests = CopyOnWriteArrayList<String>()
        init {
            closeables += this
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty().substringBefore('?')
                    requests += path
                    fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
                    return when (path) {
                        "/.well-known/t3/environment" -> json("""{"environmentId":"$environmentId","orchestrationProtocolVersion":2}""")
                        "/api/auth/session" -> json("""{"authenticated":true,"permissions":["orchestration:operate"]}""")
                        // Held back a little, so anything asked beside the connect arrives before its shell.
                        "/ws" -> MockResponse().withWebSocketUpgrade(listener).setHeadersDelay(300, TimeUnit.MILLISECONDS)
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            server.start()
        }
        private val listener = object : WebSocketListener() {
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val parsed = Json.parseToJsonElement(text)
                for (frame in (parsed as? JsonArray)?.map { it.jsonObject } ?: listOf(parsed.jsonObject)) {
                    val id = frame["id"]?.jsonPrimitive?.content
                    when (frame["_tag"]?.jsonPrimitive?.content) {
                        "Ping" -> webSocket.send("""{"_tag":"Pong"}""")
                        "Request" -> when (frame["tag"]?.jsonPrimitive?.content) {
                            "subscribeServerConfig" -> webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[{"version":1,"type":"snapshot","config":{"providers":[]}}]}""")
                            "orchestration.subscribeShell" -> webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[{"kind":"snapshot","snapshot":{"projects":[],"threads":[]}},{"kind":"synchronized"}]}""")
                        }
                    }
                }
            }
        }
        val url: String get() = server.url("/").toString()
        override fun close() { server.shutdown() }
    }

    /** Moves the main looper's clock on. */
    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    /** The view model's private last-used key (lastEnvironmentId). */
    private val LAST_ENVIRONMENT = "lastEnvironmentId"
    private val servers = mutableListOf<HangingServer>()
    private lateinit var model: TrefoilViewModel
    private val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("trefoil.ui", Context.MODE_PRIVATE)

    @After fun tearDown() {
        if (::model.isInitialized) model.viewModelScope.cancel()
        servers.forEach { it.close() }
        closeables.forEach { runCatching { it.close() } }
    }

    private fun machine(id: String, server: HangingServer) =
        SavedEnvironment(id, id.replaceFirstChar { it.uppercase() }, "https://127.0.0.1:${server.port}", "$id-token", tokenType = AccessTokenType.Bearer)

    /** Machines each probe saw, in order; filled when [start] is given probe results. */
    private val probed = CopyOnWriteArrayList<String>()

    /** With [probes], machine probes answer from it (missing: Unreachable) instead of reaching the fixtures. */
    private fun start(store: MemoryStore, lastUsed: String?, probes: Map<String, MachineProbe>? = null, shellCache: ShellCacheStore = MemoryShellCache()) {
        prefs.edit().apply { if (lastUsed == null) remove(LAST_ENVIRONMENT) else putString(LAST_ENVIRONMENT, lastUsed) }.commit()
        model = TrefoilViewModel(RuntimeEnvironment.getApplication(), store, shellCache = shellCache)
        if (probes != null) model.machineProbe = { environment, _ -> probed += environment.id; probes[environment.id] ?: MachineProbe.Unreachable }
        awaitTrue { model.environments.value == store.saved }
        model.resume()
    }

    private fun awaitTrue(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 30_000
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "Condition not met in time" }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    /** Counts connects started (each user or automatic connect moves the view model's private epoch on once). */
    private fun connects() = TrefoilViewModel::class.java.getDeclaredField("connectionEpoch").apply { isAccessible = true }.getLong(model)

    /** Lets the code under test run for [ms]; for asserting that something did not happen. */
    private fun idleFor(ms: Long) {
        val deadline = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < deadline) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }
    }

    @Test fun theLastUsedMachineConnectsAtOnceAndTheOthersAreProbedOnlyAfterItSettles() {
        val alphaServer = HangingServer(); val betaServer = HangingServer()
        val alpha = machine("alpha", alphaServer); val beta = machine("beta", betaServer)
        start(MemoryStore(listOf(alpha, beta)), lastUsed = "alpha")
        awaitTrue { alphaServer.accepted.get() >= 1 }
        assertTrue("The attempt runs without waiting for a probe", model.working.value)
        idleFor(300)
        assertEquals("No other machine is probed while the last-used one connects", 0, betaServer.accepted.get())
        assertTrue(model.machineProbes.value.isEmpty())

        // The attempt fails: quietly, then every machine is probed (the failed one too, so its card shows why).
        alphaServer.dropAll()
        awaitTrue { betaServer.accepted.get() >= 1 }
        assertNull("A failed cold-start connect raises no notice", model.notice.value)
        assertEquals(ConnectionAttempt(), model.connectionAttempt.value)
        assertTrue("alpha" in model.machineProbes.value && "beta" in model.machineProbes.value)
        alphaServer.dropAll(); betaServer.dropAll()
        awaitTrue { model.machineProbes.value.values.none { it == MachineProbe.Checking } }
        // The failed machine is not connected again (no retry storm), and nothing is left running.
        alphaServer.dropAll(); betaServer.dropAll()
        idleFor(500)
        assertFalse(model.working.value)
        assertEquals(ConnectionAttempt(), model.connectionAttempt.value)
        assertTrue("One connect and one probe at most", alphaServer.accepted.get() <= 3)
    }

    @Test fun aForgottenLastUsedMachineNeverConnectsAndTheProbesRunAsBefore() {
        val alphaServer = HangingServer()
        val alpha = machine("alpha", alphaServer)
        start(MemoryStore(listOf(alpha)), lastUsed = "gone")
        awaitTrue { model.machineProbes.value["alpha"] == MachineProbe.Checking }
        assertFalse(model.working.value)
        assertEquals(ConnectionAttempt(), model.connectionAttempt.value)
    }

    @Test fun withoutALastUsedMachineNothingConnectsBeforeTheProbes() {
        val alphaServer = HangingServer(); val betaServer = HangingServer()
        start(MemoryStore(listOf(machine("alpha", alphaServer), machine("beta", betaServer))), lastUsed = null)
        awaitTrue { model.machineProbes.value.keys == setOf("alpha", "beta") }
        assertFalse(model.working.value)
        assertEquals(ConnectionAttempt(), model.connectionAttempt.value)
    }

    @Test fun anSshOnlyLastUsedMachineWithoutASavedLoginNeverPromptsAtStart() {
        val sshOnly = SavedEnvironment("ssh", "Home", "", "ssh-token", ssh = SshProfile("127.0.0.1", 22, "fixture", "SHA256:fixture", "ssh-ed25519"))
        start(MemoryStore(listOf(sshOnly)), lastUsed = "ssh")
        idleFor(300)
        assertNull(model.sshLogin.value)
        assertEquals(ConnectionAttempt(), model.connectionAttempt.value)
    }

    @Test fun aMachineTheUserPicksDuringTheColdStartConnectWinsAndNothingAutoConnectsAfterIt() {
        val alphaServer = HangingServer(); val betaServer = HangingServer()
        val alpha = machine("alpha", alphaServer); val beta = machine("beta", betaServer)
        start(MemoryStore(listOf(alpha, beta)), lastUsed = "alpha")
        awaitTrue { alphaServer.accepted.get() >= 1 }
        model.connect(beta)
        awaitTrue { betaServer.accepted.get() >= 1 }
        val attempt = model.connectionAttempt.value.id
        // The superseded attempt settles; its probes run, but neither it nor they start another connection.
        alphaServer.dropAll()
        idleFor(500)
        assertTrue(model.working.value)
        assertEquals("The user's attempt is the one running", attempt, model.connectionAttempt.value.id)
    }

    @Test fun anUnreachableLastUsedMachineFailsQuietlyAndReturnsToThePicker() {
        val alphaServer = HangingServer(); val betaServer = HangingServer()
        start(MemoryStore(listOf(machine("alpha", alphaServer), machine("beta", betaServer))), lastUsed = "alpha", probes = emptyMap())
        awaitTrue { alphaServer.accepted.get() >= 1 }
        assertTrue("A connect that has only just started is not probed", probed.isEmpty())
        alphaServer.refuse()
        awaitTrue { "beta" in probed }
        assertNull(model.notice.value)
        assertNull("The failed selection is cleared, so the picker shows", model.state.value.environment)
        assertNull(model.state.value.error)
        assertEquals(ConnectionAttempt(), model.connectionAttempt.value)
        assertEquals(MachineProbe.Unreachable, model.machineProbes.value["alpha"])
        idleFor(500)
        val acceptedAfterSettling = alphaServer.accepted.get()
        idleFor(500)
        assertEquals("alpha is probed once and not connected again", listOf("alpha", "beta"), probed.toList())
        assertEquals(acceptedAfterSettling, alphaServer.accepted.get())
        assertEquals(1L, connects())
        assertFalse(model.working.value)
    }

    @Test fun theColdStartConnectIsProbedOnlyAfterASecondWithoutAResult() {
        val alphaServer = HangingServer()
        start(MemoryStore(listOf(machine("alpha", alphaServer))), lastUsed = "alpha", probes = emptyMap())
        awaitTrue { alphaServer.accepted.get() >= 1 }
        idleFor(200)
        advance(900)
        assertTrue("Still connecting, within the second", probed.isEmpty())
        advance(200)
        assertEquals(listOf("alpha"), probed.toList())
        assertTrue("The attempt goes on beside the probe", model.working.value)
    }

    @Test fun aColdStartConnectThatSucceedsAsksTheHostNothingTwice() {
        val server = LiveServer("alpha")
        val alpha = SavedEnvironment("alpha", "Alpha", server.url, "alpha-token", allowInsecureHttp = true, tokenType = AccessTokenType.Bearer)
        // The real prober, so a probe beside the connect would show in the requests.
        start(MemoryStore(listOf(alpha)), lastUsed = "alpha")
        awaitTrue { model.state.value.shellLive }
        idleFor(300)
        println("COLDSTART requests before the first live shell: ${server.requests}")
        // The link state is read once the shell is live: not part of the connect.
        assertEquals(listOf("/.well-known/t3/environment", "/api/auth/session", "/ws"), server.requests.filter { it != "/api/connect/link-state" })
    }

    @Test fun cacheCleanupWaitsForTheShellToHaveBeenLiveForAMoment() {
        val server = LiveServer("alpha")
        val alpha = SavedEnvironment("alpha", "Alpha", server.url, "alpha-token", allowInsecureHttp = true, tokenType = AccessTokenType.Bearer)
        val cache = MemoryShellCache(cached("gone"))
        start(MemoryStore(listOf(alpha)), lastUsed = "alpha", shellCache = cache)
        awaitTrue { model.state.value.shellLive }
        idleFor(200)
        assertTrue("Not while the first rows arrive", cache.entries.containsKey("gone"))
        advance(2_000)
        awaitTrue { !cache.entries.containsKey("gone") }
    }

    @Test fun aFailureTheProbeCannotExplainStaysLoudAndNothingAutoConnects() {
        val alphaServer = HangingServer(); val betaServer = HangingServer()
        // The machine answers but rejects the saved sign-in: the user has to pair again, so the failure is shown.
        start(MemoryStore(listOf(machine("alpha", alphaServer), machine("beta", betaServer))), lastUsed = "alpha",
            probes = mapOf("alpha" to MachineProbe.AuthFailed, "beta" to MachineProbe.Online))
        awaitTrue { alphaServer.accepted.get() >= 1 }
        alphaServer.refuse()
        awaitTrue { model.connectionAttempt.value.phase == ConnectionPhase.Failed }
        assertNotNull(model.notice.value ?: model.state.value.error)
        idleFor(500)
        assertEquals("No other machine is connected in its place", 1L, connects())
        assertEquals(0, betaServer.accepted.get())
    }

    @Test(timeout = 120_000) fun aRejectedSignInIsShownEvenWhenTheProbeFoundTheMachineUnreachable() {
        // The descriptor answers within the probe's budget, the session check then rejects the saved token. The probe (here
        // faked) only saw a timeout, but the connect's own failure is a sign-in rejection: the user must pair again.
        val server = AnsweringServer("alpha", 401)
        val alpha = SavedEnvironment("alpha", "Alpha", server.url, "alpha-token", tokenType = AccessTokenType.Bearer)
        start(MemoryStore(listOf(alpha)), lastUsed = "alpha", probes = mapOf("alpha" to MachineProbe.Unreachable))
        awaitTrue { model.connectionAttempt.value.phase == ConnectionPhase.Failed }
        assertTrue("The session check was reached", "/api/auth/session" in server.paths)
        assertNotNull(model.notice.value ?: model.state.value.error)
        assertEquals("The machine stays selected with its error", "alpha", model.state.value.environment?.id)
        assertEquals(1L, connects())
    }

    @Test(timeout = 120_000) fun anExpiredSessionSaysPairAgainAndOnlyTheUserConnectsAgain() {
        // An expired, non-renewable pairing: the session check answers 200 with `authenticated: false`.
        val server = AnsweringServer("alpha", 200, """{"authenticated":false}""")
        val alpha = SavedEnvironment("alpha", "Alpha", server.url, "alpha-token", tokenType = AccessTokenType.Bearer)
        start(MemoryStore(listOf(alpha)), lastUsed = "alpha", probes = mapOf("alpha" to MachineProbe.AuthFailed))
        awaitTrue { model.connectionAttempt.value.phase == ConnectionPhase.Failed }
        assertTrue(model.connectionAttempt.value.message, model.connectionAttempt.value.message.contains("pair again", ignoreCase = true))
        assertEquals(setOf("alpha"), model.authRejected.value.keys)
        val sessionChecks = server.paths.count { it == "/api/auth/session" }
        // Nothing automatic tries the rejected sign-in again: not a foreground return, not a network change.
        model.pause(); model.resume()
        model.onDefaultNetwork(7); model.onDefaultNetwork(8)
        idleFor(500)
        assertFalse(model.working.value)
        assertEquals(sessionChecks, server.paths.count { it == "/api/auth/session" })
        // The user's own connect runs and shows its result; the machine stays rejected.
        model.connect(alpha)
        awaitTrue { server.paths.count { it == "/api/auth/session" } > sessionChecks && model.connectionAttempt.value.phase == ConnectionPhase.Failed }
        assertTrue(model.connectionAttempt.value.message.contains("pair again", ignoreCase = true))
        assertEquals(setOf("alpha"), model.authRejected.value.keys)
    }

    @Test(timeout = 120_000) fun aProbeThatSignsInClearsTheRejection() {
        val server = AnsweringServer("alpha", 200, """{"authenticated":false}""")
        val alpha = SavedEnvironment("alpha", "Alpha", server.url, "alpha-token", tokenType = AccessTokenType.Bearer)
        val probes = java.util.concurrent.ConcurrentHashMap(mapOf("alpha" to MachineProbe.AuthFailed))
        start(MemoryStore(listOf(alpha)), lastUsed = "alpha", probes = probes)
        awaitTrue { model.connectionAttempt.value.phase == ConnectionPhase.Failed && !model.working.value }
        assertEquals("Session expired or revoked: the host's own message", "This device's sign-in expired or was revoked; pair again.", model.authRejected.value["alpha"])
        // A probe that still fails to sign in keeps it.
        model.pause(); model.resume(); idleFor(300)
        assertEquals(setOf("alpha"), model.authRejected.value.keys)
        // The machine signs in again (paired on this host meanwhile): its probe passes the session check.
        probes["alpha"] = MachineProbe.Online
        model.pause(); model.resume()
        awaitTrue { "alpha" !in model.authRejected.value }
    }

    private fun sshMachine(id: String, server: HangingServer) = SavedEnvironment(id, id.replaceFirstChar { it.uppercase() }, "", "$id-token",
        tokenType = AccessTokenType.Bearer, ssh = SshProfile("127.0.0.1", server.port, "fixture", "SHA256:fixture", "ssh-ed25519", password = "fixture-password"))

    @Test(timeout = 120_000) fun backgroundingDuringTheColdStartSshDiscoveryConnectsAgainOnTheNextForeground() {
        // The SSH server never sends its banner: the cold-start connect is still in SSH discovery, before Connecting.
        val sshServer = HangingServer()
        start(MemoryStore(listOf(sshMachine("alpha", sshServer))), lastUsed = "alpha", probes = emptyMap())
        awaitTrue { sshServer.accepted.get() >= 1 }
        assertTrue(model.working.value)
        assertEquals(1L, connects())
        model.pause()
        awaitTrue { !model.working.value }
        idleFor(200)
        assertEquals("Nothing connects in the background", 1, sshServer.accepted.get())
        model.resume()
        awaitTrue { sshServer.accepted.get() >= 2 }
        assertTrue("The cold-start connect runs again", model.working.value)
        assertNull("Still quiet: no login prompt", model.sshLogin.value)
        // Exactly one more attempt, not a loop.
        idleFor(500)
        assertEquals(2, sshServer.accepted.get())
    }

    @Test(timeout = 120_000) fun aMachineForgottenWhileBackgroundedIsNotConnectedOnTheNextForeground() {
        val sshServer = HangingServer()
        val alpha = sshMachine("alpha", sshServer)
        val store = MemoryStore(listOf(alpha))
        start(store, lastUsed = "alpha", probes = emptyMap())
        awaitTrue { sshServer.accepted.get() >= 1 }
        model.pause()
        awaitTrue { !model.working.value }
        model.forget(alpha)
        awaitTrue { model.environments.value.isEmpty() }
        model.resume()
        idleFor(500)
        assertEquals(1, sshServer.accepted.get())
        assertFalse(model.working.value)
    }

    @Test(timeout = 120_000) fun aConnectionTheUserStartedIsNotReplacedByTheColdStartAfterBackgrounding() {
        val alphaServer = HangingServer(); val betaServer = HangingServer()
        start(MemoryStore(listOf(sshMachine("alpha", alphaServer), sshMachine("beta", betaServer))), lastUsed = "alpha", probes = emptyMap())
        awaitTrue { alphaServer.accepted.get() >= 1 }
        model.connect(model.environments.value.first { it.id == "beta" })
        awaitTrue { betaServer.accepted.get() >= 1 }
        model.pause()
        awaitTrue { !model.working.value }
        model.resume()
        idleFor(500)
        assertEquals("The cold start is not re-armed once the user picked a machine", 1, alphaServer.accepted.get())
    }

    @Test fun aUrlPolicyRefusalAtColdStartIsShown() {
        // Public plain HTTP is blocked by the shared URL policy; the real prober reports it as needing attention.
        val blocked = SavedEnvironment("alpha", "Alpha", "http://203.0.113.7:3773", "alpha-token", tokenType = AccessTokenType.Bearer)
        start(MemoryStore(listOf(blocked)), lastUsed = "alpha")
        awaitTrue { model.connectionAttempt.value.phase == ConnectionPhase.Failed }
        assertNotNull(model.notice.value ?: model.state.value.error)
    }

    @Test fun whenTheLastUsedMachineIsDownAndAnotherIsOnlineExactlyOneFollowUpConnectRuns() {
        val alphaServer = HangingServer(); val betaServer = HangingServer()
        start(MemoryStore(listOf(machine("alpha", alphaServer), machine("beta", betaServer))), lastUsed = "alpha",
            probes = mapOf("beta" to MachineProbe.Online))
        awaitTrue { alphaServer.accepted.get() >= 1 }
        assertEquals(1L, connects())
        alphaServer.refuse()
        awaitTrue { betaServer.accepted.get() >= 1 }
        assertEquals("One automatic connect, to the online machine", 2L, connects())
        val alphaAccepted = alphaServer.accepted.get()
        // beta fails as well: nothing connects again, neither alpha nor beta.
        betaServer.refuse()
        awaitTrue { !model.working.value }
        idleFor(1_000)
        assertEquals(2L, connects())
        assertEquals("alpha is not retried", alphaAccepted, alphaServer.accepted.get())
        assertEquals(listOf("alpha", "beta"), probed.toList())
    }

    private fun sshWithLanRoute(lan: HangingServer) = SavedEnvironment("ssh", "Home", "", "ssh-token",
        ssh = SshProfile("127.0.0.1", 22, "fixture", "SHA256:fixture", "ssh-ed25519"),
        routes = listOf(EnvironmentRoute(RouteKind.Lan, "https://127.0.0.1:${lan.port}", RouteSource.Learned)))

    @Test fun tappingTheMachineTheColdStartConnectIsReachingMakesItTheUsersAttempt() {
        val lanServer = HangingServer()
        val home = sshWithLanRoute(lanServer)
        start(MemoryStore(listOf(home)), lastUsed = "ssh", probes = emptyMap())
        awaitTrue { lanServer.accepted.get() >= 1 }
        val attempt = model.connectionAttempt.value.id
        model.selectMachine(home)
        idleFor(100)
        assertEquals("The running attempt is kept, not restarted", attempt, model.connectionAttempt.value.id)
        assertEquals(1L, connects())
        // The LAN address fails; SSH has no saved login, and the attempt is the user's now: it asks for one.
        lanServer.refuse()
        awaitTrue { model.sshLogin.value != null }
        assertEquals(1L, connects())
    }

    @Test fun withoutATapTheColdStartConnectNeverAsksForAnSshLogin() {
        val lanServer = HangingServer()
        start(MemoryStore(listOf(sshWithLanRoute(lanServer))), lastUsed = "ssh", probes = emptyMap())
        awaitTrue { lanServer.accepted.get() >= 1 }
        lanServer.refuse()
        awaitTrue { !model.working.value }
        idleFor(200)
        assertNull(model.sshLogin.value)
        assertEquals("An SSH machine's failure is shown", ConnectionPhase.Failed, model.connectionAttempt.value.phase)
    }

    @Test fun theColdStartShowsTheCachedRowsNotLiveAndAQuietFailureKeepsTheCache() {
        val alphaServer = HangingServer(); val betaServer = HangingServer()
        val slim = cached("alpha").let { it.copy(cursor = it.cursor!!.copy(slim = true), olderSettled = CachedOlderSettled("2026-11-01T00:00:00Z", mapOf("p" to 3))) }
        val cache = MemoryShellCache(slim, cached("beta"))
        start(MemoryStore(listOf(machine("alpha", alphaServer), machine("beta", betaServer))), lastUsed = "alpha", probes = emptyMap(), shellCache = cache)
        awaitTrue { alphaServer.accepted.get() >= 1 }
        val shown = model.state.value
        assertEquals("alpha", shown.environment?.id)
        assertEquals("The cached rows show while connecting", listOf("t1", "t2"), shown.threads.map { it.id })
        assertTrue(shown.shellLoaded)
        assertEquals("With the count of older threads left out", mapOf("p" to 3), shown.olderSettled?.counts)
        assertFalse("Cached rows are never live", shown.shellLive)
        assertFalse(shown.canWrite); assertFalse(shown.canWriteThreads); assertFalse(shown.canRead)
        assertEquals(ConnectionStatus.Connecting, shown.connection)
        assertEquals("Only the machine shown at start is read", listOf("alpha"), cache.reads.toList())

        // Nothing can be written from cached rows: the action fails locally.
        model.threadAction(ThreadTarget("alpha", "t1"), ThreadAction.Settle, null)
        awaitTrue { model.notice.value != null }

        alphaServer.refuse()
        awaitTrue { "beta" in probed }
        assertNull("The failed selection is cleared", model.state.value.environment)
        idleFor(300)
        assertEquals("A quiet cold-start failure deselects and never wipes", setOf("alpha", "beta"), cache.entries.keys)
        assertEquals(listOf("t1", "t2"), cache.entries["alpha"]?.threads?.map { it.id })
        assertEquals(slim.olderSettled, cache.entries["alpha"]?.olderSettled)
    }

    @Test fun aStalledCacheReadNeverHoldsUpTheColdStartConnect() {
        val alphaServer = HangingServer()
        val cache = MemoryShellCache(cached("alpha")).apply { readGate = CompletableDeferred() }
        start(MemoryStore(listOf(machine("alpha", alphaServer))), lastUsed = "alpha", probes = emptyMap(), shellCache = cache)
        awaitTrue { alphaServer.accepted.get() >= 1 }
        assertEquals("The connect started while the read is stalled", listOf("alpha"), cache.reads.toList())
        assertEquals(ConnectionStatus.Connecting, model.state.value.connection)
        assertTrue(model.state.value.threads.isEmpty())
        // The read finishes while the connect is still before its shell subscription: the rows show, never live.
        cache.readGate!!.complete(Unit)
        awaitTrue { model.state.value.threads.isNotEmpty() }
        assertFalse(model.state.value.shellLive); assertFalse(model.state.value.canWriteThreads)
        assertEquals(ConnectionStatus.Connecting, model.state.value.connection)
    }

    @Test fun aCacheReadOverlappingAForgetIsNeverRestored() {
        val alphaServer = HangingServer(); val betaServer = HangingServer()
        val cache = MemoryShellCache(cached("alpha"), cached("beta")).apply { readGate = CompletableDeferred() }
        val store = MemoryStore(listOf(machine("alpha", alphaServer), machine("beta", betaServer)))
        start(store, lastUsed = null, probes = emptyMap(), shellCache = cache)
        model.connect(store.saved.first { it.id == "alpha" })
        awaitTrue { "alpha" in cache.reads }
        model.forget(store.saved.first { it.id == "alpha" })
        awaitTrue { store.saved.none { it.id == "alpha" } }
        cache.readGate!!.complete(Unit)
        idleFor(300)
        assertTrue(model.state.value.threads.isEmpty())
        assertFalse(cache.entries.containsKey("alpha"))
    }

    @Test fun forgettingAMachineWipesItsCacheEntryOnly() {
        val alphaServer = HangingServer(); val betaServer = HangingServer()
        val cache = MemoryShellCache(cached("alpha"), cached("beta"))
        val store = MemoryStore(listOf(machine("alpha", alphaServer), machine("beta", betaServer)))
        start(store, lastUsed = null, probes = emptyMap(), shellCache = cache)
        model.forget(store.saved.first { it.id == "alpha" })
        awaitTrue { !cache.entries.containsKey("alpha") && store.saved.none { it.id == "alpha" } }
        idleFor(200)
        assertEquals(setOf("beta"), cache.entries.keys)
    }

    @Test fun entriesOfMachinesNoLongerSavedAreRemovedAtStart() {
        val alphaServer = HangingServer()
        val cache = MemoryShellCache(cached("alpha"), cached("gone"))
        start(MemoryStore(listOf(machine("alpha", alphaServer))), lastUsed = "gone", probes = emptyMap(), shellCache = cache)
        // No machine gets a live shell here: the cleanup runs anyway, later.
        advance(20_000)
        awaitTrue { !cache.entries.containsKey("gone") }
        assertEquals(setOf("alpha"), cache.entries.keys)
        assertTrue("A machine no longer saved shows nothing", model.state.value.threads.isEmpty())
    }
}
