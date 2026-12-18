package com.tajchert.trefoil

import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.ui.HandoffOptionsLoad
import com.tajchert.trefoil.ui.ThreadAdoption
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class HandoffControllerTest {
    private class Fake : TrefoilClient {
        override val state = MutableStateFlow(ClientState(environment = SavedEnvironment("env", "Here", "https://here.example", "unused"), connection = ConnectionStatus.Connected,
            canWrite = true, canWriteThreads = true, shellLive = true, threadHandoffSupported = true, selectedThreadId = "t", threads = listOf(ThreadSummary("t", "p", "T"))))
        val starts = mutableListOf<List<String?>>()
        val cancels = mutableListOf<Pair<String, String?>>()
        val reads = mutableListOf<String>()
        var gate = CompletableDeferred<Unit>().apply { complete(Unit) }
        var failure: Exception? = null
        override suspend fun handoffOptions(threadId: String): List<ThreadHandoffOption> { reads += threadId; return listOf(ThreadHandoffOption("b", "B")) }
        override suspend fun startHandoff(threadId: String, environmentId: String, projectId: String?, turnItemId: String?) {
            starts += listOf(threadId, environmentId, projectId, turnItemId); gate.await(); failure?.let { throw it }
        }
        override suspend fun cancelHandoff(threadId: String, turnItemId: String?, handoffId: String?) { cancels += threadId to turnItemId; gate.await(); failure?.let { throw it } }
        val adopts = mutableListOf<Pair<String, String>>()
        var adoptGate = CompletableDeferred<Unit>().apply { complete(Unit) }
        var adoptFailure: Exception? = null
        override suspend fun adoptHandoff(environmentId: String, threadId: String) { adopts += environmentId to threadId; adoptGate.await(); adoptFailure?.let { throw it } }
        override suspend fun pair(pairingUrl: String, name: String, allowInsecureHttp: Boolean): SavedEnvironment = error("unused")
        override suspend fun connect(environment: SavedEnvironment) {}
        override suspend fun disconnect() {}
        override suspend fun selectThread(threadId: String) {}
        override suspend fun sendMessage(text: String) {}
        override suspend fun respond(requestId: String, decision: String, answers: Map<String, List<String>>) {}
        override suspend fun reconnect() {}
        override fun close() {}
    }

    private fun <T> run(block: suspend CoroutineScope.(Fake, HandoffController, MutableList<String>) -> T) = runBlocking {
        val fake = Fake()
        val notices = mutableListOf<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val controller = HandoffController(scope, fake, notify = { notices += it })
        // A wait that never comes true fails the test instead of hanging the run.
        try { withTimeout(30_000) { controller.state.first { it.environmentId == "env" }; block(fake, controller, notices) } } finally { scope.cancel() }
    }

    @Test fun theSheetOpensOnlyForAMovableThreadAndReadsOptions() = run { fake, controller, _ ->
        controller.openSheet()
        assertEquals("t", controller.state.value.sheet?.threadId)
        val loaded = controller.state.first { it.options["t"] is HandoffOptionsLoad.Loaded }
        assertEquals(listOf("t"), fake.reads)
        assertEquals(listOf(ThreadHandoffOption("b", "B")), (loaded.options["t"] as HandoffOptionsLoad.Loaded).options)
        controller.closeSheet()
        fake.state.value = fake.state.value.copy(selectedThreadHandoff = ThreadHandoff(HandoffState.Pending, "h", "b", "B"))
        controller.openSheet()
        assertNull("A move under way takes no second one", controller.state.value.sheet)
    }

    @Test fun aSecondTapWhileInFlightSendsNothing() = run { fake, controller, _ ->
        fake.gate = CompletableDeferred()
        controller.openSheet()
        controller.start("t", "b", null, null)
        controller.start("t", "b", null, null)
        controller.state.first { it.busy.isNotEmpty() }
        fake.gate.complete(Unit)
        val done = controller.state.first { it.busy.isEmpty() }
        assertEquals(1, fake.starts.size)
        assertNull("A successful move closes the sheet", done.sheet)
    }

    @Test fun aFailedMoveStaysInTheSheetAndAnswersReportElsewhere() = run { fake, controller, notices ->
        fake.failure = IllegalStateException("rejected")
        controller.openSheet()
        controller.start("t", "b", null, null)
        assertEquals("Could not move the thread.", controller.state.first { it.sheet?.error != null }.sheet?.error)
        controller.closeSheet()
        fake.failure = UncertainOutcomeException("lost")
        controller.cancel("t", "i")
        controller.state.first { it.busy.isEmpty() && fake.cancels.isNotEmpty() }
        withTimeout(30_000) { while (notices.isEmpty()) delay(10) }
        assertTrue(notices.single().contains("uncertain"))
        assertEquals(listOf("t" to "i"), fake.cancels)
    }

    @Test fun theServersReasonIsShownAndOnlyTheSheetsOwnMoveTouchesTheSheet() = run { fake, controller, notices ->
        fake.failure = ThreadHandoffRefused("The thread is running a turn. Stop it, then move it.")
        controller.openSheet()
        controller.start("t", "b", null, null)
        assertEquals("The thread is running a turn. Stop it, then move it.", controller.state.first { it.sheet?.error != null }.sheet?.error)
        // An answer to the agent's request leaves the open sheet and its error alone, and reports elsewhere.
        fake.failure = null
        controller.start("t", "b", null, "i")
        controller.state.first { it.busy.isEmpty() && fake.starts.size == 2 }
        assertEquals("t", controller.state.value.sheet?.threadId)
        assertNotNull(controller.state.value.sheet?.error)
        fake.failure = IllegalStateException("rejected")
        controller.cancel("t", "i")
        withTimeout(30_000) { while (notices.isEmpty()) delay(10) }
        assertEquals(listOf("Could not decline the move."), notices)
        assertEquals("The thread is running a turn. Stop it, then move it.", controller.state.value.sheet?.error)
    }

    @Test fun movesNameWhyTheyCannotBeAnswered() {
        val ready = ClientState(connection = ConnectionStatus.Connected, canWriteThreads = true, threadHandoffSupported = true)
        assertNull(handoffBlockedReason(ready))
        assertNull("Servers that cannot move threads say nothing", handoffBlockedReason(ready.copy(threadHandoffSupported = false, canWriteThreads = false)))
        assertEquals("Reconnect to answer.", handoffBlockedReason(ready.copy(connection = ConnectionStatus.Reconnecting)))
        assertTrue(handoffBlockedReason(ready.copy(canWriteThreads = false))!!.startsWith("Only someone who can run agents"))
    }

    @Test fun aNewConnectionDropsOptionsAndTheSheet() = run { fake, controller, _ ->
        controller.openSheet()
        controller.state.first { it.options["t"] is HandoffOptionsLoad.Loaded }
        fake.state.value = fake.state.value.copy(connection = ConnectionStatus.Reconnecting)
        val reset = controller.state.first { it.options.isEmpty() }
        assertNull(reset.sheet)
    }

    @Test fun movesAreOfferedOnlyWhenTheServerAndConnectionAllow() {
        val ready = ClientState(connection = ConnectionStatus.Connected, canWriteThreads = true, threadHandoffSupported = true, selectedThreadId = "t")
        assertTrue(canStartThreadHandoff(ready))
        assertFalse(canStartThreadHandoff(ready.copy(threadHandoffSupported = false)))
        assertFalse(canStartThreadHandoff(ready.copy(canWriteThreads = false)))
        assertFalse(canStartThreadHandoff(ready.copy(connection = ConnectionStatus.Reconnecting)))
        assertTrue("A failed move can be tried again", canStartThreadHandoff(ready.copy(selectedThreadHandoff = ThreadHandoff(HandoffState.Failed, "h", "b", "B"))))
        assertFalse(canStartThreadHandoff(ready.copy(selectedThreadHandoff = ThreadHandoff(HandoffState.Departed, "h", "b", "B"))))
        assertTrue(canAnswerThreadHandoff(ready.copy(selectedThreadHandoff = ThreadHandoff(HandoffState.Departed, "h", "b", "B"))))
    }

    private val limited = ThreadLinkOrigin("Laptop", access = "operate")
    private val there = SavedEnvironment("env-b", "B", "https://b.example", "unused")

    /** The selected thread arrived over a limited link: the card offers a take-over. */
    private fun Fake.awaitAdoption(threadId: String = "thread:import:a") {
        state.value = state.value.copy(selectedThreadId = threadId, threads = listOf(ThreadSummary(threadId, "p", "Moved", linkOrigin = limited)))
    }

    private val moved = ThreadTarget("env", "thread:import:a")

    /** The shell goes stale (the controller notes it) and comes back live, as after a reconnect: a fresh snapshot. */
    private suspend fun Fake.freshSnapshot(controller: HandoffController, threads: List<ThreadSummary> = state.value.threads) {
        state.value = state.value.copy(connection = ConnectionStatus.Reconnecting, shellLive = false)
        controller.state.first { s -> s.claims.values.all { it.phase == AdoptPhase.Taken || it.sawStale } }
        state.value = state.value.copy(connection = ConnectionStatus.Connected, shellLive = true, threads = threads)
    }

    @Test fun takingOverIsOfferedOnlyForAThreadAwaitingItAndOnlyWhileLive() = run { fake, controller, _ ->
        assertNull(threadAdoption(controller.state.value, fake.state.value))
        fake.awaitAdoption()
        assertEquals(ThreadAdoption("env", "thread:import:a", "Laptop"), threadAdoption(controller.state.value, fake.state.value))
        val full = fake.state.value.copy(threads = listOf(ThreadSummary("thread:import:a", "p", "Moved", linkOrigin = ThreadLinkOrigin("Laptop", "full-access"))))
        assertNull("A full-access link needs no take-over", threadAdoption(controller.state.value, full))
        val moving = fake.state.value.copy(selectedThreadHandoff = ThreadHandoff(HandoffState.Pending, "h", "b", "B"))
        assertNull("A move under way shows its own card", threadAdoption(controller.state.value, moving))
        assertNull("Another selection has no card", threadAdoption(controller.state.value, fake.state.value.copy(selectedThreadId = "x")))
        val ready = fake.state.value
        assertTrue(canAdoptThread(ready))
        assertNull(adoptBlockedReason(ready))
        assertTrue("Adopting does not need linked environments", canAdoptThread(ready.copy(threadHandoffSupported = false)))
        assertFalse(canAdoptThread(ready.copy(connection = ConnectionStatus.Reconnecting)))
        assertEquals("Reconnect to take it over.", adoptBlockedReason(ready.copy(connection = ConnectionStatus.Reconnecting)))
        assertFalse("Stale or read-only sessions cannot take over", canAdoptThread(ready.copy(canWriteThreads = false)))
        assertTrue(adoptBlockedReason(ready.copy(canWriteThreads = false))!!.startsWith("Only someone who can run agents"))
        assertFalse("A shell catching up cannot take over", canAdoptThread(ready.copy(shellLive = false)))
        assertEquals("Catching up with this machine…", adoptBlockedReason(ready.copy(shellLive = false)))
    }

    @Test fun takeOverIsSentOnceAndHidesTheCardUntilTheShellCatchesUp() = run { fake, controller, _ ->
        fake.awaitAdoption()
        fake.adoptGate = CompletableDeferred()
        controller.adopt("env", "thread:import:a")
        controller.adopt("env", "thread:import:a")
        val inFlight = controller.state.first { it.claims[moved]?.phase == AdoptPhase.InFlight }
        assertTrue(threadAdoption(inFlight, fake.state.value)!!.inFlight)
        fake.adoptGate.complete(Unit)
        val done = controller.state.first { it.claims[moved]?.phase == AdoptPhase.Taken }
        assertEquals(listOf("env" to "thread:import:a"), fake.adopts)
        assertNull(threadAdoption(done, fake.state.value))
        controller.adopt("env", "thread:import:a")
        fake.freshSnapshot(controller)
        controller.adopt("env", "thread:import:a")
        delay(50)
        assertEquals("A taken-over thread is not sent again, even after a reconnect", 1, fake.adopts.size)
    }

    @Test fun aRefusedTakeOverShowsTheServersReasonOnTheCard() = run { fake, controller, notices ->
        fake.awaitAdoption()
        fake.adoptFailure = ThreadHandoffRefused("Only the owner can take this thread over.")
        controller.adopt("env", "thread:import:a")
        val refused = controller.state.first { it.adoptErrors.isNotEmpty() }
        assertEquals("Only the owner can take this thread over.", threadAdoption(refused, fake.state.value)?.error)
        assertTrue("A refusal releases the claim", refused.claims.isEmpty())
        assertTrue(notices.isEmpty())
        fake.adoptFailure = IllegalStateException("not sent")
        controller.adopt("env", "thread:import:a")
        assertEquals("Could not take over the thread.", controller.state.first { it.adoptErrors.values.singleOrNull() == "Could not take over the thread." && it.claims.isEmpty() }.adoptErrors.values.single())
        assertEquals(2, fake.adopts.size)
    }

    @Test fun anUncertainTakeOverBlocksEveryTapUntilAFreshSnapshotStillOffersIt() = run { fake, controller, notices ->
        fake.awaitAdoption()
        fake.adoptFailure = UncertainOutcomeException("lost")
        controller.adopt("env", "thread:import:a")
        withTimeout(30_000) { while (notices.isEmpty()) delay(10) }
        assertTrue(notices.single().contains("uncertain"))
        val uncertain = controller.state.first { it.claims[moved]?.phase == AdoptPhase.Uncertain }
        assertTrue("An uncertain take-over is reconciled, not shown as refused", uncertain.adoptErrors.isEmpty())
        assertTrue(threadAdoption(uncertain, fake.state.value)!!.uncertain)
        fake.adoptFailure = null
        controller.adopt("env", "thread:import:a")
        fake.state.value = fake.state.value.copy(threads = fake.state.value.threads + ThreadSummary("x", "p", "X"))
        controller.adopt("env", "thread:import:a")
        delay(50)
        assertEquals("No tap is sent before a fresh snapshot", 1, fake.adopts.size)
        fake.freshSnapshot(controller)
        controller.state.first { moved !in it.claims }
        delay(50)
        assertEquals("Nothing is sent by itself after the snapshot", 1, fake.adopts.size)
        controller.adopt("env", "thread:import:a")
        controller.state.first { it.claims[moved]?.phase == AdoptPhase.Taken }
        assertEquals(2, fake.adopts.size)
    }

    @Test fun anUncertainTakeOverThatWentThroughHidesTheCard() = run { fake, controller, _ ->
        fake.awaitAdoption()
        fake.adoptFailure = UncertainOutcomeException("lost")
        controller.adopt("env", "thread:import:a")
        controller.state.first { it.claims[moved]?.phase == AdoptPhase.Uncertain }
        fake.freshSnapshot(controller, listOf(ThreadSummary("thread:import:a", "p", "Moved", linkOrigin = limited.copy(adopted = true))))
        val settled = controller.state.first { it.claims[moved]?.phase == AdoptPhase.Taken }
        assertNull(threadAdoption(settled, fake.state.value))
        assertEquals(1, fake.adopts.size)
    }

    @Test fun takeOverIsNotSentWhileDisconnectedStaleOrForAnotherMachine() = run { fake, controller, _ ->
        fake.awaitAdoption()
        fake.state.value = fake.state.value.copy(connection = ConnectionStatus.Reconnecting)
        controller.adopt("env", "thread:import:a")
        fake.state.value = fake.state.value.copy(connection = ConnectionStatus.Connected, canWriteThreads = false)
        controller.adopt("env", "thread:import:a")
        fake.state.value = fake.state.value.copy(canWriteThreads = true, shellLive = false)
        controller.adopt("env", "thread:import:a")
        fake.state.value = fake.state.value.copy(shellLive = true)
        controller.adopt("env-b", "thread:import:a")
        fake.state.value = fake.state.value.copy(threads = listOf(ThreadSummary("thread:import:a", "p", "Moved")))
        controller.adopt("env", "thread:import:a")
        delay(50)
        assertTrue("A stale tap is checked against the current connection and row", fake.adopts.isEmpty())
        assertTrue(controller.state.value.claims.isEmpty())
    }

    @Test fun aMoveThatLandsIsTakenOverOnceWhenThisClientConnectsThere() = run { fake, controller, _ ->
        controller.start("t", "env-b", null, null)
        controller.state.first { FollowedMove("env", "t") in it.moves && it.busy.isEmpty() }
        fake.state.value = fake.state.value.copy(threads = listOf(ThreadSummary("t", "p", "T", handoff = ThreadHandoff(HandoffState.Departed, "h", "env-b", "B", threadId = "thread:import:a"))))
        val target = ThreadTarget("env-b", "thread:import:a")
        controller.state.first { target in it.follows }
        // "Open on B": the connection switches there; the landed thread is listed, still behind its limited link.
        val landed = ThreadSummary("thread:import:a", "p", "T", linkOrigin = limited)
        fake.state.value = fake.state.value.copy(environment = there, connection = ConnectionStatus.Connecting, shellLive = false, threads = emptyList(), selectedThreadId = null)
        fake.state.value = fake.state.value.copy(connection = ConnectionStatus.Connected, shellLive = true, threads = listOf(landed))
        controller.state.first { it.claims[target]?.phase == AdoptPhase.Taken && it.follows.isEmpty() }
        fake.state.value = fake.state.value.copy(threads = listOf(landed, ThreadSummary("x", "p", "X")))
        delay(50)
        assertEquals(listOf("env-b" to "thread:import:a"), fake.adopts)
    }

    @Test fun anAutomaticTakeOverThatWasNotSentKeepsFollowingAndAnUncertainOneIsReported() = run { fake, controller, notices ->
        controller.start("t", "env-b", null, null)
        controller.state.first { it.moves.isNotEmpty() && it.busy.isEmpty() }
        fake.state.value = fake.state.value.copy(threads = listOf(ThreadSummary("t", "p", "T", handoff = ThreadHandoff(HandoffState.Departed, "h", "env-b", "B", threadId = "thread:import:a"))))
        val target = ThreadTarget("env-b", "thread:import:a")
        controller.state.first { target in it.follows }
        val landed = ThreadSummary("thread:import:a", "p", "T", linkOrigin = limited)
        // Taking over while the shell catches up waits; the follow stays.
        fake.state.value = fake.state.value.copy(environment = there, shellLive = false, threads = listOf(landed))
        delay(50)
        assertTrue(fake.adopts.isEmpty())
        assertTrue(target in controller.state.value.follows)
        fake.adoptFailure = IllegalStateException("Switch to that machine first.")
        fake.state.value = fake.state.value.copy(shellLive = true)
        withTimeout(30_000) { while (fake.adopts.isEmpty()) delay(10) }
        controller.state.first { target in it.follows && it.claims.isEmpty() }
        assertTrue("Nothing sent is no failure to show", notices.isEmpty())
        fake.adoptFailure = UncertainOutcomeException("lost")
        fake.state.value = fake.state.value.copy(threads = listOf(landed, ThreadSummary("x", "p", "X")))
        controller.state.first { it.claims[target]?.phase == AdoptPhase.Uncertain && it.follows.isEmpty() }
        withTimeout(30_000) { while (notices.isEmpty()) delay(10) }
        assertTrue("The automatic take-over reports its uncertain outcome", notices.single().contains("uncertain"))
        assertEquals(2, fake.adopts.size)
    }

    @Test fun aMoveWithAnUncertainReplyIsStillFollowedAndARefusedOneIsNot() = run { fake, controller, notices ->
        fake.failure = ThreadHandoffRefused("no")
        controller.openSheet()
        controller.start("t", "env-b", null, null)
        controller.state.first { it.sheet?.error != null }
        assertTrue("A refused move is not followed", controller.state.value.moves.isEmpty())
        controller.closeSheet()
        fake.failure = UncertainOutcomeException("lost")
        controller.start("t", "env-b", null, "i")
        controller.state.first { it.busy.isEmpty() && fake.starts.size == 2 }
        withTimeout(30_000) { while (notices.isEmpty()) delay(10) }
        assertTrue(FollowedMove("env", "t") in controller.state.value.moves)
        fake.state.value = fake.state.value.copy(threads = listOf(ThreadSummary("t", "p", "T", handoff = ThreadHandoff(HandoffState.Departed, "h", "env-b", "B", threadId = "thread:import:a"))))
        controller.state.first { ThreadTarget("env-b", "thread:import:a") in it.follows && it.moves.isEmpty() }
        Unit
    }

    @Test fun aRefusedAutomaticTakeOverStaysQuietAndAFailedMoveIsNotFollowed() = run { fake, controller, notices ->
        fake.adoptFailure = ThreadHandoffRefused("no")
        controller.start("t", "env-b", null, null)
        controller.state.first { it.moves.isNotEmpty() && it.busy.isEmpty() }
        fake.state.value = fake.state.value.copy(threads = listOf(ThreadSummary("t", "p", "T", handoff = ThreadHandoff(HandoffState.Failed, "h", "env-b", "B", lastError = "x"))))
        controller.state.first { it.moves.isEmpty() }
        assertTrue(controller.state.value.follows.isEmpty())
        controller.start("t", "env-b", null, null)
        controller.state.first { it.moves.isNotEmpty() && it.busy.isEmpty() }
        fake.state.value = fake.state.value.copy(threads = listOf(ThreadSummary("t", "p", "T", handoff = ThreadHandoff(HandoffState.Departed, "h2", "env-b", "B", threadId = "thread:import:b"))))
        controller.state.first { it.follows.isNotEmpty() }
        fake.state.value = fake.state.value.copy(environment = there, threads = listOf(ThreadSummary("thread:import:b", "p", "T", linkOrigin = limited)))
        withTimeout(30_000) { while (fake.adopts.isEmpty()) delay(10) }
        controller.state.first { it.claims.isEmpty() && it.follows.isEmpty() }
        delay(50)
        assertTrue(notices.isEmpty())
        assertTrue(controller.state.value.adoptErrors.isEmpty())
    }

    @Test fun aLandedThreadThatNeedsNoTakeOverIsDropped() = run { fake, controller, _ ->
        controller.start("t", "env-b", null, null)
        controller.state.first { it.moves.isNotEmpty() && it.busy.isEmpty() }
        fake.state.value = fake.state.value.copy(threads = listOf(ThreadSummary("t", "p", "T", handoff = ThreadHandoff(HandoffState.Departed, "h", "env-b", "B", threadId = "thread:import:a"))))
        controller.state.first { it.follows.isNotEmpty() }
        fake.state.value = fake.state.value.copy(environment = there, threads = listOf(ThreadSummary("thread:import:a", "p", "T", linkOrigin = ThreadLinkOrigin("L", "full-access"))))
        controller.state.first { it.follows.isEmpty() }
        delay(50)
        assertTrue(fake.adopts.isEmpty())
    }
}
