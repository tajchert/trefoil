package com.tajchert.trefoil.ui

import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.withUiOverlays
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** The narrow state views equal across transcript-only changes, and answer every question their screens ask as the full state does. */
class StateViewsTest {
    private val environment = SavedEnvironment("env", "Env", "https://e.test", "t")
    private val base = ClientState(environment = environment, connection = ConnectionStatus.Connected, canWrite = true, sideChatsSupported = true,
        projects = listOf(Project("p", "Project")), threads = listOf(ThreadSummary("t", "p", "Thread", "running"), ThreadSummary("u", "p", "Other")),
        selectedThreadId = "t", activeRunId = "run", canStop = true, canSteer = true,
        promptSuggestion = null)
    private fun streaming(text: String) = base.copy(messages = listOf(
        ConversationMessage("m0", "user", "Start", runId = "run"), ConversationMessage("m1", "assistant", text, streaming = true, runId = "run")))

    @Test fun textDeltasLeaveBothViewsEqual() {
        assertEquals(streaming("a").composerView(), streaming("ab").composerView())
        assertEquals(streaming("a").threadListView(), streaming("ab").threadListView())
        assertEquals(streaming("a").threadListView(), base.threadListView())
    }

    @Test fun composerViewChangesWithWhatTheComposerShows() {
        assertNotEquals(streaming("a").composerView(), streaming("a").copy(queuedMessages = listOf(QueuedMessage("run", "q", "next"))).composerView())
        assertNotEquals(streaming("a").composerView(), streaming("a").copy(canWrite = false).composerView())
        // From nothing to an assistant message to a user message: the menu's "has conversation" and side-chat availability.
        assertNotEquals(base.composerView(), base.copy(messages = listOf(ConversationMessage("a", "assistant", "hi"))).composerView())
        assertNotEquals(base.copy(messages = listOf(ConversationMessage("a", "assistant", "hi"))).composerView(), streaming("a").composerView())
    }

    @Test fun composerHelpersAnswerAsOnTheFullState() {
        val states = listOf(base, streaming("a"), base.copy(messages = listOf(ConversationMessage("a", "assistant", "hi"))),
            streaming("a").copy(activeRunId = null, canStop = false, canSteer = false), streaming("a").copy(canWrite = false))
        states.forEach { full ->
            val view = full.composerView()
            listOf(false, true).forEach { draft ->
                assertEquals(sideChatsAvailable(full, draft), sideChatsAvailable(view, draft))
                assertEquals(sideChatQuestion("/side why?", full, draft), sideChatQuestion("/side why?", view, draft))
                assertEquals(resolveComposerButton(full, draft, "text", false, false), resolveComposerButton(view, draft, "text", false, false))
                assertEquals(composerPlaceholder(full, draft), composerPlaceholder(view, draft))
                assertEquals(promptSuggestionCandidate(full, draft, "", false, true, emptySet()), promptSuggestionCandidate(view, draft, "", false, true, emptySet()))
            }
            assertEquals(full.threadBusy, view.threadBusy)
            assertEquals(full.messages.isNotEmpty(), view.messages.isNotEmpty())
            assertEquals(composerModelPickerAvailable(full), composerModelPickerAvailable(view))
        }
    }

    /**
     * Every ClientState field is classified for both views: passed through, or blanked/narrowed. A new field fails here until
     * it is added to [ALL_FIELDS], and to a view's blanked set if that screen does not read it (see StateViews.kt).
     */
    @Test fun everyClientStateFieldIsClassifiedForBothViews() {
        val fields = ClientState::class.java.declaredFields.filterNot { java.lang.reflect.Modifier.isStatic(it.modifiers) }
            .onEach { it.isAccessible = true }
        assertEquals("Classify new ClientState fields in StateViews.kt and this test", ALL_FIELDS, fields.map { it.name }.toSet())
        val full = streaming("a").copy(
            queuedMessages = listOf(QueuedMessage("run", "q", "next")), queueHeld = true,
            busy = true, error = "e", threadError = "r", hostPressure = null, familiesRead = setOf("t"))
        val defaults = ClientState()
        listOf(full.composerView() to COMPOSER_BLANKED, full.threadListView() to LIST_BLANKED).forEach { (view, blanked) ->
            assertEquals(blanked - ALL_FIELDS, emptySet<String>())
            fields.forEach { field ->
                when (field.name) {
                    in blanked -> if (field.name !in COMPOSER_NARROWED || blanked !== COMPOSER_BLANKED)
                        assertEquals("${field.name} is blanked", field.get(defaults), field.get(view))
                    else -> assertEquals("${field.name} passes through", field.get(full), field.get(view))
                }
            }
        }
    }

    @Test fun overlaysKeepTheSameInstanceWhenNothingApplies() {
        val state = streaming("a")
        assertSame(state, withUiOverlays(state, null, false))
        assertEquals(state.copy(error = "Nope"), withUiOverlays(state, "Nope", false))
        assertEquals(state.copy(busy = true), withUiOverlays(state, null, true))
        assertEquals("Server", withUiOverlays(state.copy(error = "Server"), null, true).error)
    }

    @Test fun threadListModelMatchesTheStepByStepDerivation() {
        val now = java.time.Instant.parse("2026-12-18T12:00:00Z").toEpochMilli()
        val threads = (0 until 40).map { i ->
            ThreadSummary("t$i", if (i % 3 == 0) "p" else "q", "Thread $i", if (i % 5 == 0) "running" else "idle",
                updatedAt = "2026-12-${(i % 17 + 1).toString().padStart(2, '0')}T10:00:00Z", branch = "feat/b$i", latestMessage = "message $i",
                pinnedAt = if (i % 11 == 0) "2026-12-01T00:00:00Z" else null, archived = i % 13 == 0, pendingRequestKind = if (i % 7 == 0) "approval" else null)
        }
        val projects = listOf(Project("p", "Alpha"), Project("q", "Beta")).associateBy { it.id }
        listOf(null, "p").forEach { projectId ->
            listOf("", "  thread 1 ", "alpha", "feat/b2").forEach { query ->
                ThreadFilter.entries.forEach { filter ->
                    val model = threadListModel(ThreadListInputs(threads, "env", projects, projectId, query, filter, now, null))
                    val listed = threadListRows(threads, "env")
                    val inProject = listed.filter { projectId == null || it.projectId == projectId }
                    val filtered = inProject.filter { thread -> query.isBlank() || listOf(thread.title, thread.latestMessage, projects[thread.projectId]?.title.orEmpty(), thread.branch.orEmpty()).any { it.contains(query.trim(), ignoreCase = true) } }
                    val shelves = threadShelves(filtered, now)
                    assertEquals(olderSettledSections(threadSections(shelves, filter), null, projectId, threads, filter, query), model.sections)
                    assertEquals(threadFilterCounts(shelves), model.counts)
                    assertEquals(0, model.olderUnloaded)
                }
            }
        }
    }

    private val bigShell = (0 until 250).map { ThreadSummary("t$it", "p", "Thread $it") }
    private fun bigInputs(query: String, now: Long = 0L) = ThreadListInputs(bigShell, "env", emptyMap(), null, query, ThreadFilter.All, now, null)

    @Test fun churnFasterThanAComputeStillLandsResultsAndEndsOnTheLatestInputs() = runBlocking {
        val first = bigInputs("")
        val firstRows = searchedThreadRows(first)
        val searches = AtomicInteger()
        val landed = mutableListOf<ThreadListModel>()
        val source = MutableStateFlow(first)
        val job = launch {
            produceThreadListModels(source, threadListModel(first, firstRows), firstRows, Dispatchers.Default,
                search = { searches.incrementAndGet(); Thread.sleep(40); searchedThreadRows(it) }) { landed += it }
        }
        // A new query every 5 ms against a 40 ms search: each run completes and the next takes the newest query.
        repeat(30) { i -> source.value = bigInputs("Thread $i"); delay(5) }
        val landedDuringChurn = landed.size
        withTimeout(5_000) { while (landed.lastOrNull()?.inputs != bigInputs("Thread 29")) delay(10) }
        job.cancel()
        assertTrue("results land while inputs keep changing", landedDuringChurn > 0)
        assertTrue("stale inputs are dropped, not each computed (${searches.get()})", searches.get() < 30)
        assertEquals(threadListModel(bigInputs("Thread 29")), landed.last())
    }

    @Test fun theClockAloneReshelvesWithoutSearchingAgainAndEqualInputsAreSkipped() = runBlocking {
        val first = bigInputs("Thread 1")
        val firstRows = searchedThreadRows(first)
        val searches = AtomicInteger()
        val landed = mutableListOf<ThreadListModel>()
        val source = MutableStateFlow(first)
        val job = launch {
            produceThreadListModels(source, threadListModel(first, firstRows), firstRows, Dispatchers.Default,
                search = { searches.incrementAndGet(); searchedThreadRows(it) }) { landed += it }
        }
        delay(50)
        assertEquals("the first inputs are not computed again", 0, landed.size)
        source.value = bigInputs("Thread 1", now = 60_000L)
        withTimeout(5_000) { while (landed.isEmpty()) delay(5) }
        job.cancel()
        assertEquals(0, searches.get())
        assertEquals(threadListModel(bigInputs("Thread 1", now = 60_000L)), landed.single())
    }

    @Test fun aLaggingModelIsNotCurrentButAClockTickAloneIs() {
        val model = threadListModel(bigInputs("Thread"))
        assertTrue(threadListModelCurrent(model, bigInputs("Thread", now = 99L)))
        assertFalse(threadListModelCurrent(model, bigInputs("")))
    }

    private companion object {
        val ALL_FIELDS = setOf("threadError", "environment", "connection", "projects", "threads", "selectedThreadId", "messages", "activities", "requests", "unansweredRequestIds",
            "models", "activeRunId", "error", "busy", "canWrite", "canWriteThreads", "canRead", "threadActionsConfigured", "settlementUndo",
            "providers", "runs", "promptSuggestion", "attempts", "screens", "selectedRuntimeMode", "selectedModel", "selectedModelOptions",
            "selectedProviderLocked", "defaultRuntimeMode", "defaultThreadEnvMode", "defaultModelSelection", "projectDefaults",
            "modelPreferences", "canWriteSettings", "subagents", "backgroundWork", "threadStopSupported", "issuesSupported",
            "issueLinkedThreadsSupported", "queuedMessages", "queueHeld", "runResume", "forkPoint", "canSteer", "canStop", "canReadUsage", "canManageProviders",
            "usageAccessAnswers", "activeRoute", "shellLoaded", "shellLive", "olderSettled", "familiesRead", "localServers", "previewTunnelSetting",
            "previewTunnelDisabled", "portForwards", "inspector", "sideChatsSupported", "attachmentUploads", "threadWorkspaceMovesSupported",
            "checkpoints", "threadPullRequests", "pullRequestsSupported", "pullRequestChecksSupported", "canWriteSourceControl",
            "threadHandoffSupported", "commandOutputStreamingSupported", "selectedThreadHandoff", "hostPressure", "threadHistory", "threadGroupsSupported", "threadGroupsEnabled",
            "addProjectConfig", "projectClones", "projectClonesLoaded", "canReadFiles", "pastedSecretFilesSupported", "threadFindSupported")
        /** Narrowed rather than reset: a constant marker transcript, and the selected thread only. */
        val COMPOSER_NARROWED = setOf("messages", "threads")
        val COMPOSER_BLANKED = COMPOSER_NARROWED + setOf("activities", "requests", "attempts", "subagents", "backgroundWork", "checkpoints",
            "threadPullRequests", "threadHistory", "inspector", "hostPressure", "olderSettled", "familiesRead", "settlementUndo")
        val LIST_BLANKED = setOf("threadError", "messages", "activities", "requests", "runs", "attempts", "promptSuggestion", "subagents", "backgroundWork",
            "queuedMessages", "queueHeld", "runResume", "forkPoint", "checkpoints", "threadPullRequests", "threadHistory", "inspector", "selectedThreadHandoff",
            "activeRunId", "canSteer", "canStop", "familiesRead")
    }
}
