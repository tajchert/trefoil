package com.tajchert.trefoil

import com.tajchert.trefoil.core.model.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class PastedKeysControllerTest {
    private class Fake : TrefoilClient {
        override val state = MutableStateFlow(ClientState(environment = SavedEnvironment("env", "Here", "https://here.example", "unused"), connection = ConnectionStatus.Connected,
            canWrite = true, canWriteThreads = true, shellLive = true, selectedThreadId = "t", pastedSecretFilesSupported = true))
        val stored = CopyOnWriteArrayList<String>()
        @Volatile var gate = CompletableDeferred(Unit)
        /** By value; the others succeed. */
        @Volatile var failures = emptyMap<String, Exception>()
        override suspend fun storePastedSecret(environmentId: String, threadId: String, value: String): String {
            stored += value; gate.await(); failures[value]?.let { throw it }; return "file-of-$value"
        }
        override suspend fun pair(pairingUrl: String, name: String, allowInsecureHttp: Boolean): SavedEnvironment = error("unused")
        override suspend fun connect(environment: SavedEnvironment) {}
        override suspend fun disconnect() {}
        override suspend fun selectThread(threadId: String) {}
        override suspend fun sendMessage(text: String) {}
        override suspend fun respond(requestId: String, decision: String, answers: Map<String, List<String>>) {}
        override suspend fun reconnect() {}
        override fun close() {}
    }

    private val tracked = AtomicInteger()
    private fun keys(vararg values: String) = PastedKeyOffer("", "", values.joinToString("\n"), values.map { PastedSecret(it, "KEY", it) })
    private fun run(block: suspend CoroutineScope.(Fake, PastedKeysController) -> Unit) = runBlocking {
        val fake = Fake()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val controller = PastedKeysController(scope, fake, track = { tracked.incrementAndGet(); it() })
        try { withTimeout(30_000) { block(fake, controller) } } finally { scope.cancel() }
    }
    private fun PastedKeysController.open(env: String = "env") = state.value.offers[env]?.get("t")
    private suspend fun PastedKeysController.settled(): PastedKeyOffer {
        state.first { it.offers["env"]?.get("t")?.status != PastedKeyStatus.Saving }
        return open()!!
    }

    @Test fun nothingIsStoredUntilTheUserSaysSoAndThenOnce() = run { fake, controller ->
        val offer = keys("one")
        controller.offer("env", "t", offer)
        controller.offer("env", "t", keys("other"))
        assertSame("An open offer stays", offer, controller.open())
        assertTrue(fake.stored.isEmpty())
        fake.gate = CompletableDeferred()
        controller.save("env", "t")
        controller.save("env", "t")
        assertEquals(PastedKeyStatus.Saving, controller.open()!!.status)
        assertFalse("Not while it is being saved", controller.take("env", "t", controller.open()!!))
        fake.gate.complete(Unit)
        val saved = controller.settled()
        assertEquals(PastedKeyStatus.Saved, saved.status)
        assertEquals(listOf("file-of-one"), saved.files)
        controller.save("env", "t")
        assertEquals(listOf("one"), fake.stored.toList())
        assertEquals(1, tracked.get())
        assertFalse("Only the open one", controller.take("env", "t", offer))
        assertTrue(controller.take("env", "t", saved))
        assertFalse("Once", controller.take("env", "t", saved))
        assertNull(controller.open())
        assertFalse(controller.state.value.toString().contains("one"))
    }

    @Test fun aFailureStopsAndSavingAgainSendsOnlyWhatIsLeft() = run { fake, controller ->
        fake.failures = mapOf("two" to PastedSecretRefused("Could not store the secret."))
        controller.offer("env", "t", keys("one", "two", "three"))
        controller.save("env", "t")
        val failed = controller.settled()
        assertEquals(PastedKeyStatus.Failed("Could not store the secret."), failed.status)
        assertEquals(listOf("one", "two"), fake.stored.toList())
        assertEquals("one\ntwo\nthree", failed.pastedAsText("").first)
        fake.failures = emptyMap()
        controller.save("env", "t")
        assertEquals(listOf("file-of-one", "file-of-two", "file-of-three"), controller.settled().files)
        assertEquals(listOf("one", "two", "two", "three"), fake.stored.toList())
    }

    @Test fun anUncertainOutcomeStaysUnknownAndIsNeverReplayed() = run { fake, controller ->
        fake.failures = mapOf("one" to UncertainOutcomeException("unknown"))
        controller.offer("env", "t", keys("one"))
        controller.save("env", "t")
        assertEquals(PastedKeyStatus.Unknown, controller.settled().status)
        fake.state.value = fake.state.value.copy(connection = ConnectionStatus.Disconnected)
        fake.state.value = fake.state.value.copy(connection = ConnectionStatus.Connected)
        assertEquals(PastedKeyStatus.Unknown, controller.open()!!.status)
        assertEquals(1, fake.stored.size)
    }

    @Test fun anotherFailureNeverShowsItsOwnText() = run { fake, controller ->
        fake.failures = mapOf("one" to IllegalStateException("internal one"))
        controller.offer("env", "t", keys("one"))
        controller.save("env", "t")
        assertEquals(PastedKeyStatus.Failed("Could not save the secret. Try again."), controller.settled().status)
    }

    @Test fun nothingIsSentOfflineStaleUnsupportedOrForAnotherMachine() = run { fake, controller ->
        controller.offer("env", "t", keys("one"))
        controller.offer("other", "t", keys("one"))
        controller.save("other", "t")
        val good = fake.state.value
        for (state in listOf(good.copy(connection = ConnectionStatus.Disconnected), good.copy(shellLive = false), good.copy(canWriteThreads = false), good.copy(pastedSecretFilesSupported = false))) {
            fake.state.value = state
            controller.save("env", "t")
            val ui = pastedKeysUi(controller.state.value, state, controller)
            assertFalse(ui.canStore); assertNotNull(ui.blockedReason)
            assertNotNull("Still there to paste as text", ui.offer)
        }
        assertTrue(fake.stored.isEmpty())
        assertEquals(PastedKeyStatus.Offered, controller.open()!!.status)
        assertEquals(PastedKeyStatus.Offered, controller.open("other")!!.status)
    }

    @Test fun theComposerIsToldWhatItWaitsForAndNeverLacksAPermissionItOnlyHasNotReadYet() = run { fake, controller ->
        val good = fake.state.value
        fun reason(state: ClientState) = pastedKeysUi(controller.state.value, state, controller).blockedReason
        assertNull(reason(good))
        assertEquals("Reconnect to save privately.", reason(good.copy(connection = ConnectionStatus.Reconnecting, shellLive = false, canWriteThreads = false)))
        assertEquals("Catching up with this machine…", reason(good.copy(shellLive = false, canWriteThreads = false)))
        assertEquals("Only someone who can run agents on this machine can save privately.", reason(good.copy(canWriteThreads = false)))
    }

    @Test fun aComposersCallbacksStayWithItsOwnThread() = run { fake, controller ->
        val ui = pastedKeysUi(controller.state.value, fake.state.value, controller)
        assertEquals(ThreadTarget("env", "t"), ui.target)
        fake.state.value = fake.state.value.copy(selectedThreadId = "u")
        ui.onOffer(keys("one"))
        ui.onSave()
        assertEquals(PastedKeyStatus.Offered, controller.open()!!.status)
        assertTrue(fake.stored.isEmpty())
        assertNull("Not in the other thread", pastedKeysUi(controller.state.value, fake.state.value, controller).offer)
        assertTrue(ui.onTake(controller.open()!!))
    }

    @Test fun leavingTheThreadStopsTheKeysThatAreLeft() = run { fake, controller ->
        fake.gate = CompletableDeferred()
        controller.offer("env", "t", keys("one", "two", "three"))
        controller.save("env", "t")
        while (fake.stored.isEmpty()) yield()
        fake.state.value = fake.state.value.copy(selectedThreadId = "u")
        fake.gate.complete(Unit)
        val stopped = controller.settled()
        assertTrue(stopped.status is PastedKeyStatus.Failed)
        assertEquals(listOf("file-of-one"), stopped.files)
        assertEquals(listOf("one"), fake.stored.toList())
        fake.state.value = fake.state.value.copy(selectedThreadId = "t")
        assertEquals("Coming back sends nothing", 1, fake.stored.size)
        controller.save("env", "t")
        assertEquals(listOf("file-of-one", "file-of-two", "file-of-three"), controller.settled().files)
        assertEquals(listOf("one", "two", "three"), fake.stored.toList())
    }

    @Test fun forgettingAMachineDropsItsKeysAndIgnoresLateResults() = run { fake, controller ->
        fake.gate = CompletableDeferred()
        controller.offer("env", "t", keys("one", "two"))
        controller.offer("other", "t", keys("kept"))
        controller.save("env", "t")
        while (fake.stored.isEmpty()) yield()
        controller.clear("env")
        fake.gate.complete(Unit)
        repeat(50) { yield() }
        assertNull(controller.open())
        assertEquals("No further key is sent", listOf("one"), fake.stored.toList())
        assertNotNull(controller.open("other"))
    }
}
