package com.tajchert.trefoil

import com.tajchert.trefoil.core.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class WorkspaceRecoveryControllerTest {
    private val gone = "This thread's workspace folder no longer exists or is not a directory: /work/app"

    private class Fake(thread: ThreadSummary, connection: ConnectionStatus = ConnectionStatus.Connected) : TrefoilClient {
        override val state = MutableStateFlow(ClientState(environment = SavedEnvironment("env", "Here", "https://here.example", "unused"), connection = connection,
            projects = listOf(Project("p", "App", "/work/app")), selectedThreadId = thread.id, threads = listOf(thread)))
        val checks = java.util.Collections.synchronizedList(mutableListOf<Pair<String, String>>())
        val answers = ArrayDeque<suspend () -> Boolean>()
        /** Completes with each check's count when that check's RPC starts. */
        val started = kotlinx.coroutines.channels.Channel<Int>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        override suspend fun checkWorkspacePath(environmentId: String, path: String): Boolean {
            checks += environmentId to path
            val answer = synchronized(answers) { answers.removeFirstOrNull() } ?: { false }
            started.trySend(checks.size)
            return answer()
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

    /** [answers] are queued before the controller starts, so its first check reads them. */
    private suspend fun kotlinx.coroutines.channels.Channel<Int>.drop(count: Int): Int { repeat(count) { receive() }; return receive() }

    private fun run(fake: Fake, vararg answers: suspend () -> Boolean, block: suspend CoroutineScope.(Fake, WorkspaceRecoveryController) -> Unit) = runBlocking {
        fake.answers += answers
        // Unconfined: the controller handles every snapshot as it is set. On another thread, StateFlow may skip a short-lived one.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try { withTimeout(30_000) { block(fake, WorkspaceRecoveryController(scope, fake)) } } finally { scope.cancel() }
    }

    @Test fun aMissingCwdIsCheckedOnceAndStaysWhileStillGone() = run(Fake(ThreadSummary("t", "p", "T", lastError = gone, latestRunId = "r1"))) { fake, controller ->
        val missing = controller.state.first { it?.check == WorkspaceCheck.Missing }!!
        assertEquals(WorkspaceMissing("env", "t", "/work/app", canChangeProject = true, check = WorkspaceCheck.Missing, failure = "r1"), missing)
        assertTrue(missing.blocksSending)
        assertEquals(listOf("env" to "/work/app"), fake.checks)
    }

    @Test fun checkAgainClearsOnlyWhenTheFolderExists() = run(Fake(ThreadSummary("t", "p", "T", lastError = gone, latestRunId = "r1"))) { fake, controller ->
        val shown = controller.state.first { it?.check == WorkspaceCheck.Missing }!!
        fake.answers += { false }
        controller.checkAgain(shown)
        controller.state.first { it?.check == WorkspaceCheck.Missing && fake.checks.size == 2 }
        fake.answers += { true }
        controller.checkAgain(shown)
        controller.state.first { it == null }
        assertEquals(3, fake.checks.size)
        // The same failure stays cleared; a new run failing on the folder is checked again.
        fake.state.value = fake.state.value.copy(threads = listOf(ThreadSummary("t", "p", "T", lastError = gone, latestRunId = "r2")))
        controller.state.first { it?.check == WorkspaceCheck.Missing }
        assertEquals(4, fake.checks.size)
    }

    @Test fun aFailedCheckKeepsTheStateButNeverBlocksSending() = run(Fake(ThreadSummary("t", "p", "T", lastError = gone)), { error("no filesystem read") }) { _, controller ->
        val failed = controller.state.first { it?.check == WorkspaceCheck.Failed }!!
        assertFalse(failed.blocksSending)
        assertEquals("/work/app", failed.path)
    }

    private val gate = CompletableDeferred<Boolean>()
    @Test fun aSecondTapWhileCheckingSendsNothing() = run(Fake(ThreadSummary("t", "p", "T", lastError = gone)), { gate.await() }) { fake, controller ->
        assertEquals(1, fake.started.receive())
        val shown = controller.state.first { it?.checking == true }!!
        // The first RPC is in flight and its reply held: both taps are dropped.
        controller.checkAgain(shown); controller.checkAgain(shown)
        delay(50)
        assertTrue(fake.started.tryReceive().isFailure)
        assertEquals(1, fake.checks.size)
        gate.complete(true)
        controller.state.first { it == null }
        assertEquals(1, fake.checks.size)
    }

    @Test fun checkAgainIgnoresAStateFromAnotherThread() = run(Fake(ThreadSummary("t", "p", "T", lastError = gone, latestRunId = "r1"))) { fake, controller ->
        val shown = controller.state.first { it?.check == WorkspaceCheck.Missing }!!
        val other = ThreadSummary("u", "p", "U", lastError = gone, latestRunId = "r9")
        fake.answers += { gate.await() }
        // The selection moves; the old card's tap must not check (or report on) the previous thread.
        fake.state.value = fake.state.value.copy(selectedThreadId = "u", threads = fake.state.value.threads + other)
        assertEquals(2, fake.started.drop(1))
        controller.checkAgain(shown)
        delay(50)
        assertEquals(2, fake.checks.size)
        assertEquals("u", controller.state.first { it?.threadId == "u" }!!.threadId)
        gate.complete(false)
    }

    @Test fun aClearedFailureIsCheckedAfreshWhenItReturns() = run(Fake(ThreadSummary("t", "p", "T", lastError = gone, latestRunId = "r1")), { true }) { fake, controller ->
        fake.started.receive()
        controller.state.first { it == null }
        // The shell clears the error, then the same run fails on the same folder again: not suppressed by the old "found".
        fake.state.value = fake.state.value.copy(threads = listOf(ThreadSummary("t", "p", "T", latestRunId = "r1")))
        fake.answers += { false }
        fake.state.value = fake.state.value.copy(threads = listOf(ThreadSummary("t", "p", "T", lastError = gone, latestRunId = "r1")))
        controller.state.first { it?.check == WorkspaceCheck.Missing }
        assertEquals(2, fake.checks.size)
    }

    @Test fun aLateCompletionForAClearedFailureIsIgnored() = run(Fake(ThreadSummary("t", "p", "T", lastError = gone, latestRunId = "r1")), { gate.await() }) { fake, controller ->
        fake.started.receive()
        fake.state.value = fake.state.value.copy(threads = listOf(ThreadSummary("t", "p", "T", latestRunId = "r1")))
        controller.state.first { it == null }
        val held = CompletableDeferred<Boolean>()
        fake.answers += { held.await() }
        fake.state.value = fake.state.value.copy(threads = listOf(ThreadSummary("t", "p", "T", lastError = gone, latestRunId = "r1")))
        assertEquals(2, fake.started.receive())
        // The first (dropped) check answers "found" while the fresh one still runs: the card stays.
        gate.complete(true)
        delay(50)
        assertEquals(WorkspaceCheck.Checking, controller.state.value?.check)
        held.complete(false)
        controller.state.first { it?.check == WorkspaceCheck.Missing }
    }

    @Test fun aScratchThreadCannotChangeProject() {
        val state = ClientState(environment = SavedEnvironment("env", "Here", "https://here.example", "unused"),
            projects = listOf(Project("p", "Scratch", "/work/app", isScratch = true)), selectedThreadId = "t", threads = listOf(ThreadSummary("t", "p", "T", lastError = gone)))
        assertFalse(missingWorkspaceCandidate(state)!!.canChangeProject)
        assertTrue(missingWorkspaceCandidate(state.copy(projects = listOf(Project("p", "App", "/work/app"))))!!.canChangeProject)
    }

    @Test fun aSideChatCannotChangeProject() {
        val state = ClientState(environment = SavedEnvironment("env", "Here", "https://here.example", "unused"),
            projects = listOf(Project("p", "App", "/work/app")), selectedThreadId = "t", threads = listOf(ThreadSummary("t", "p", "T", lastError = gone, sideChat = true)))
        assertFalse(missingWorkspaceCandidate(state)!!.canChangeProject)
    }

    @Test fun otherErrorsAndOtherPathsAreNotMissing() {
        fun state(thread: ThreadSummary) = ClientState(environment = SavedEnvironment("env", "Here", "https://here.example", "unused"),
            projects = listOf(Project("p", "App", "/work/app")), selectedThreadId = thread.id, threads = listOf(thread))
        assertNull(missingWorkspaceCandidate(state(ThreadSummary("t", "p", "T", lastError = "boom"))))
        assertNull("An earlier workspace", missingWorkspaceCandidate(state(ThreadSummary("t", "p", "T", lastError = gone, worktreePath = "/work/wt"))))
        val worktree = missingWorkspaceCandidate(state(ThreadSummary("t", "p", "T", worktreePath = "/work/wt",
            lastError = "This thread's workspace folder no longer exists or is not a directory: /work/wt. Restore the folder at this path before retrying.")))!!
        assertEquals("/work/wt", worktree.key.path)
        assertFalse("A worktree thread cannot change project", worktree.canChangeProject)
    }

    @Test fun nothingIsCheckedOffline() = run(Fake(ThreadSummary("t", "p", "T", lastError = gone), ConnectionStatus.Disconnected)) { fake, controller ->
        assertEquals(WorkspaceCheck.Unchecked, controller.state.first { it != null }!!.check)
        assertTrue(fake.checks.isEmpty())
        fake.state.value = fake.state.value.copy(connection = ConnectionStatus.Connected)
        controller.state.first { it?.check == WorkspaceCheck.Missing }
        assertEquals(1, fake.checks.size)
    }
}
