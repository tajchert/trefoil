package com.tajchert.trefoil

import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.ui.ComposerButton
import com.tajchert.trefoil.ui.ComposerPrimary
import com.tajchert.trefoil.ui.ThreadWorkspaceUi
import com.tajchert.trefoil.ui.heldComposerButton
import com.tajchert.trefoil.ui.workspaceBlocksSending
import com.tajchert.trefoil.ui.workspaceOffersScratch
import com.tajchert.trefoil.ui.workspaceProjectChoices
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class WorkspaceMoveControllerTest {
    private val app = Project("p", "App", "/work/app")
    private val web = Project("w", "Web", "/work/web")
    private val scratch = Project("s", "Scratch", "/scratch", isScratch = true)

    private class Fake(thread: ThreadSummary, projects: List<Project>) : TrefoilClient {
        override val state = MutableStateFlow(ClientState(environment = SavedEnvironment("env", "Here", "https://here.example", "unused"),
            connection = ConnectionStatus.Connected, canWriteThreads = true, shellLive = true, threadWorkspaceMovesSupported = true,
            projects = projects, selectedThreadId = thread.id, threads = listOf(thread)))
        val moves = java.util.Collections.synchronizedList(mutableListOf<Triple<String, String, ThreadWorkspaceTarget>>())
        var answer: suspend () -> ThreadWorkspaceMove? = { ThreadWorkspaceMove("w", "/work/web") }
        var refresh: suspend () -> Unit = { error("no refresh") }
        override suspend fun refreshThreads() = refresh()
        override suspend fun moveThreadWorkspace(environmentId: String, threadId: String, target: ThreadWorkspaceTarget): ThreadWorkspaceMove? {
            moves += Triple(environmentId, threadId, target)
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

    private fun run(thread: ThreadSummary = ThreadSummary("t", "p", "T"), projects: List<Project> = listOf(app, web, scratch),
        block: suspend CoroutineScope.(Fake, WorkspaceMoveController, MutableList<String>) -> Unit) = runBlocking {
        val fake = Fake(thread, projects)
        val notices = java.util.Collections.synchronizedList(mutableListOf<String>())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val ids = java.util.concurrent.atomic.AtomicInteger()
        try { withTimeout(30_000) { block(fake, WorkspaceMoveController(scope, fake, notify = { notices += it }, newSheetId = { "sheet-${ids.incrementAndGet()}" }), notices) } }
        finally { scope.cancel() }
    }

    private val WorkspaceMoveController.sheetId: String get() = state.value.sheet!!.id
    private val key = workspaceMoveKey("env", "t")

    @Test fun moveIsOfferedOnlyWhenSupportedWritableLiveAndEligible() {
        val base = Fake(ThreadSummary("t", "p", "T"), listOf(app)).state.value
        assertTrue(canMoveThreadWorkspace(base))
        assertFalse(canMoveThreadWorkspace(base.copy(threadWorkspaceMovesSupported = false)))
        assertFalse(canMoveThreadWorkspace(base.copy(connection = ConnectionStatus.Reconnecting)))
        assertFalse(canMoveThreadWorkspace(base.copy(canWriteThreads = false)))
        assertFalse("a stale (cached) shell", canMoveThreadWorkspace(base.copy(shellLive = false)))
        fun with(thread: ThreadSummary) = canMoveThreadWorkspace(base.copy(threads = listOf(thread)))
        assertFalse(with(ThreadSummary("t", "p", "T", archivedAt = "2026-01-01T00:00:00Z")))
        assertFalse(with(ThreadSummary("t", "p", "T", relationshipToParent = "subagent", parentThreadId = "x")))
        assertFalse(with(ThreadSummary("t", "p", "T", deletedAt = "2026-01-01T00:00:00Z")))
        assertFalse("side chats stay in their project", with(ThreadSummary("t", "p", "T", sideChat = true)))
        assertFalse("a move is waiting", canMoveThreadWorkspace(base.copy(selectedThreadHandoff = ThreadHandoff(HandoffState.Pending, "h", "e2", "Mini"))))
        assertTrue("a failed move does not block", canMoveThreadWorkspace(base.copy(selectedThreadHandoff = ThreadHandoff(HandoffState.Failed, "h", "e2", "Mini"))))
    }

    private val sideChatGone = ThreadSummary("t", "p", "T", sideChat = true, lastError = "This thread's workspace folder no longer exists or is not a directory: /work/app")

    @Test fun aSideChatWhoseFolderIsGoneMayOnlyContinueInScratch() = run(sideChatGone) { fake, controller, _ ->
        assertTrue(canMoveThreadWorkspace(fake.state.value))
        controller.openSheet(WorkspaceMoveMode.Project)
        assertNull("never to another project", controller.state.value.sheet)
        controller.openSheet(WorkspaceMoveMode.Scratch)
        val id = controller.sheetId
        controller.move(id, ThreadWorkspaceTarget.Project("w"))
        assertEquals(WORKSPACE_MOVE_UNAVAILABLE, controller.state.value.sheet?.error)
        assertTrue(fake.moves.isEmpty())
        controller.move(id, ThreadWorkspaceTarget.Scratch)
        controller.state.first { it.sheet == null }
        assertEquals(listOf(Triple("env", "t", ThreadWorkspaceTarget.Scratch)), fake.moves.toList())
    }

    @Test fun sheetListsProjectsWithTheCurrentOneMarkedAndScratch() {
        val choices = workspaceProjectChoices(listOf(web, scratch, app), ThreadSummary("t", "p", "T"))
        assertEquals(listOf("p", "w"), choices.map { it.project.id })
        assertTrue(choices[0].current); assertFalse("same folder: nothing to move", choices[0].selectable)
        assertTrue(choices[1].selectable)
        // On its own worktree the thread can move back to its project's root.
        assertTrue(workspaceProjectChoices(listOf(app), ThreadSummary("t", "p", "T", worktreePath = "/wt/t")).single().selectable)
        assertTrue(workspaceOffersScratch(listOf(app, scratch), ThreadSummary("t", "p", "T")))
        assertFalse(workspaceOffersScratch(listOf(app, scratch), ThreadSummary("t", "s", "T")))
    }

    @Test fun aSuccessfulMoveIsSentOnceAndClosesTheSheet() = run { fake, controller, notices ->
        controller.openSheet(WorkspaceMoveMode.Project)
        assertEquals(WorkspaceMoveSheet("sheet-1", "env", "t", WorkspaceMoveMode.Project), controller.state.value.sheet)
        val id = controller.sheetId
        controller.move(id, ThreadWorkspaceTarget.Project("w"))
        controller.move(id, ThreadWorkspaceTarget.Project("w"))
        controller.state.first { it.sheet == null && it.busy.isEmpty() }
        assertEquals(listOf(Triple("env", "t", ThreadWorkspaceTarget.Project("w") as ThreadWorkspaceTarget)), fake.moves)
        assertTrue(notices.isEmpty())
    }

    @Test fun aRefusalShowsTheServerReasonAndAllowsAnotherTry() = run { fake, controller, _ ->
        fake.answer = { throw ThreadWorkspaceRefused("Thread has unfinished work") }
        controller.openSheet(WorkspaceMoveMode.Scratch)
        controller.move(controller.sheetId, ThreadWorkspaceTarget.Scratch)
        val sheet = controller.state.first { it.sheet?.error != null && it.busy.isEmpty() }.sheet!!
        assertEquals("Thread has unfinished work", sheet.error)
        assertFalse(sheet.settled)
        assertTrue("a refusal leaves nothing to reconcile", controller.state.value.reconciling.isEmpty())
        fake.answer = { null }
        controller.move(sheet.id, ThreadWorkspaceTarget.Scratch)
        controller.state.first { it.sheet == null }
        assertEquals(2, fake.moves.size)
    }

    @Test fun aPartialMoveIsFinalAndHeldUntilTheShellShowsTheThreadElsewhere() = run { fake, controller, _ ->
        fake.answer = { throw ThreadWorkspacePartiallyMoved("Scheduled tasks were not updated.") }
        controller.openSheet(WorkspaceMoveMode.Project)
        controller.move(controller.sheetId, ThreadWorkspaceTarget.Project("w"))
        val sheet = controller.state.first { it.sheet?.error != null && it.busy.isEmpty() }.sheet!!
        assertEquals("The thread moved, but not every step finished (Scheduled tasks were not updated). Check its project before changing it again.", sheet.error)
        assertTrue(sheet.settled)
        controller.move(sheet.id, ThreadWorkspaceTarget.Project("w"))
        // Closing and reopening offers no second move while the shell still shows the old placement.
        controller.closeSheet(sheet.id)
        controller.openSheet(WorkspaceMoveMode.Project)
        assertNull(controller.state.value.sheet)
        assertFalse(controller.state.value.allows(fake.state.value))
        delay(50)
        assertEquals(1, fake.moves.size)
        fake.state.value = fake.state.value.copy(threads = listOf(ThreadSummary("t", "w", "T")))
        controller.state.first { it.reconciling.isEmpty() }
        assertTrue(controller.state.value.allows(fake.state.value))
        controller.openSheet(WorkspaceMoveMode.Project)
        assertNotNull(controller.state.value.sheet)
    }

    @Test fun anUnknownOutcomeSaysSoAndIsNotRetried() = run { fake, controller, _ ->
        fake.answer = { throw UncertainOutcomeException("lost") }
        val refreshed = CompletableDeferred<Unit>()
        fake.refresh = { refreshed.await() }
        controller.openSheet(WorkspaceMoveMode.Project)
        controller.move(controller.sheetId, ThreadWorkspaceTarget.Project("w"))
        val sheet = controller.state.first { it.sheet?.error != null && it.busy.isEmpty() }.sheet!!
        assertEquals(WORKSPACE_MOVE_UNKNOWN, sheet.error)
        assertTrue(sheet.settled)
        assertEquals(setOf(key), controller.state.value.reconciling.keys)
        controller.move(sheet.id, ThreadWorkspaceTarget.Project("w"))
        delay(50)
        assertEquals(1, fake.moves.size)
        // A fresh snapshot is authoritative even when the thread did not move.
        refreshed.complete(Unit)
        controller.state.first { it.reconciling.isEmpty() }
    }

    @Test fun aShellThatTurnsLiveAgainReconcilesAnUnknownOutcome() = run { fake, controller, _ ->
        fake.answer = { throw UncertainOutcomeException("lost") }
        controller.openSheet(WorkspaceMoveMode.Project)
        controller.move(controller.sheetId, ThreadWorkspaceTarget.Project("w"))
        controller.state.first { it.reconciling.isNotEmpty() && it.busy.isEmpty() }
        fake.state.value = fake.state.value.copy(shellLive = false)
        delay(50)
        assertFalse("not yet synchronized", controller.state.value.reconciling.isEmpty())
        fake.state.value = fake.state.value.copy(shellLive = true)
        controller.state.first { it.reconciling.isEmpty() }
    }

    @Test fun aStaleSheetOrAnotherSelectedThreadSendsNothing() = run { fake, controller, _ ->
        controller.openSheet(WorkspaceMoveMode.Project)
        val first = controller.sheetId
        controller.closeSheet(first)
        controller.openSheet(WorkspaceMoveMode.Scratch)
        val second = controller.sheetId
        controller.move(first, ThreadWorkspaceTarget.Project("w"))
        controller.closeSheet(first)
        assertEquals("a stale dismiss leaves the new sheet", second, controller.state.value.sheet?.id)
        fake.state.value = fake.state.value.copy(threads = listOf(ThreadSummary("t", "p", "T"), ThreadSummary("u", "p", "U")), selectedThreadId = "u")
        controller.move(second, ThreadWorkspaceTarget.Scratch)
        assertEquals(WORKSPACE_MOVE_UNAVAILABLE, controller.state.value.sheet?.error)
        assertTrue(fake.moves.isEmpty())
    }

    @Test fun aMoveCancelledAfterDispatchReleasesItsKeyButWaitsForTheShell() = run { fake, controller, _ ->
        val sent = CompletableDeferred<Unit>()
        fake.answer = { sent.complete(Unit); awaitCancellation() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val own = WorkspaceMoveController(scope, fake)
        own.openSheet(WorkspaceMoveMode.Project)
        own.move(own.sheetId, ThreadWorkspaceTarget.Project("w"))
        sent.await()
        assertEquals(setOf(key), own.state.value.busy)
        scope.cancel()
        own.state.first { it.busy.isEmpty() }
        assertEquals(setOf(key), own.state.value.reconciling.keys)
    }

    @Test fun aMoveCancelledBeforeItStartedReleasesItsKey() = run { fake, _, _ ->
        // A dispatcher that holds every task until it is drained: the launched move is cancelled before it starts.
        val queued = ArrayDeque<Runnable>()
        val held = object : CoroutineDispatcher() { override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) { queued += block } }
        val scope = CoroutineScope(SupervisorJob() + held)
        val own = WorkspaceMoveController(scope, fake)
        own.openSheet(WorkspaceMoveMode.Project)
        own.move(own.sheetId, ThreadWorkspaceTarget.Project("w"))
        assertEquals(setOf(key), own.state.value.busy)
        scope.cancel()
        while (queued.isNotEmpty()) queued.removeFirst().run()
        assertTrue(own.state.value.busy.isEmpty())
        assertTrue("never sent", own.state.value.reconciling.isEmpty() && fake.moves.isEmpty())
    }

    @Test fun nothingIsSentWhenTheStateNoLongerAllowsIt() = run { fake, controller, _ ->
        controller.openSheet(WorkspaceMoveMode.Project)
        fake.state.value = fake.state.value.copy(shellLive = false)
        controller.move(controller.sheetId, ThreadWorkspaceTarget.Project("w"))
        assertEquals(WORKSPACE_MOVE_UNAVAILABLE, controller.state.value.sheet?.error)
        fake.state.value = fake.state.value.copy(shellLive = true, projects = listOf(app))
        controller.move(controller.sheetId, ThreadWorkspaceTarget.Project("w"))
        assertEquals("That project is no longer available.", controller.state.value.sheet?.error)
        assertTrue(fake.moves.isEmpty())
    }

    @Test fun aSheetIsNotOpenedForAnIneligibleThread() = run(ThreadSummary("t", "p", "T", archivedAt = "2026-01-01T00:00:00Z")) { fake, controller, _ ->
        controller.openSheet(WorkspaceMoveMode.Project)
        assertNull(controller.state.value.sheet)
        controller.move("sheet-1", ThreadWorkspaceTarget.Project("w"))
        assertTrue(fake.moves.isEmpty())
    }

    @Test fun aResultAfterTheSheetClosedIsNotified() = run { fake, controller, notices ->
        val held = CompletableDeferred<Unit>()
        fake.answer = { held.await(); throw ThreadWorkspaceRefused("Thread is archived") }
        controller.openSheet(WorkspaceMoveMode.Project)
        val id = controller.sheetId
        controller.move(id, ThreadWorkspaceTarget.Project("w"))
        controller.closeSheet(id)
        held.complete(Unit)
        controller.state.first { it.busy.isEmpty() }
        assertEquals(listOf("Thread is archived"), notices.toList())
    }

    @Test fun aDroppedConnectionClosesTheSheet() = run { fake, controller, _ ->
        controller.openSheet(WorkspaceMoveMode.Project)
        controller.state.first { it.sheet != null }
        fake.state.value = fake.state.value.copy(connection = ConnectionStatus.Reconnecting)
        controller.state.first { it.sheet == null }
    }

    @Test fun onlyTheSelectedThreadsBlockingStateHoldsSends() {
        val missing = WorkspaceMissing("env", "t", "/work/app", canChangeProject = true, check = WorkspaceCheck.Missing)
        assertTrue(workspaceBlocksSending(ThreadWorkspaceUi(missing = missing), "env", "t"))
        assertFalse(workspaceBlocksSending(ThreadWorkspaceUi(missing = missing), "env", "u"))
        assertFalse("same thread id on another environment", workspaceBlocksSending(ThreadWorkspaceUi(missing = missing), "env2", "t"))
        assertFalse("a failed check never blocks", workspaceBlocksSending(ThreadWorkspaceUi(missing = missing.copy(check = WorkspaceCheck.Failed)), "env", "t"))
        assertFalse(workspaceBlocksSending(ThreadWorkspaceUi(), "env", "t"))
    }

    @Test fun moveKeysAreScopedToTheEnvironment() {
        val state = WorkspaceMoveState(busy = setOf(workspaceMoveKey("env", "t")))
        assertTrue(state.blocks("env", "t"))
        assertFalse(state.blocks("env2", "t"))
    }

    @Test fun stopKeepsPrecedenceWhileSendsAreHeld() {
        val running = ClientState(canWrite = true, canStop = true)
        assertEquals(ComposerButton(ComposerPrimary.Stop, true), heldComposerButton(ComposerButton(ComposerPrimary.Steer, true), running, stopPending = false))
        assertEquals(ComposerButton(ComposerPrimary.Stop, false), heldComposerButton(ComposerButton(ComposerPrimary.Queue, true), running, stopPending = true))
        assertEquals(ComposerButton(ComposerPrimary.Send, false), heldComposerButton(ComposerButton(ComposerPrimary.Send, true), ClientState(canWrite = true), stopPending = false))
    }
}
