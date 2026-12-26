package com.tajchert.trefoil.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.test.junit4.createComposeRule
import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.session.ComposerDraft
import com.tajchert.trefoil.core.session.ComposerDraftKey
import com.tajchert.trefoil.core.session.ComposerDraftPersistence
import com.tajchert.trefoil.core.session.ComposerDraftStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ConversationUiTest {
    @get:Rule val compose = createComposeRule()

    private fun clickLabeled(label: String) = SemanticsMatcher("onClickLabel == $label") { it.config.getOrNull(SemanticsActions.OnClick)?.label == label }

    @Test fun failedCommandStaysCollapsedUntilTheEntryIsOpened() {
        val activity = mutableStateOf(ToolActivity("command", "Run", kind = "command_execution", status = "running", input = "check"))
        compose.setContent { MaterialTheme { WorkGroup(listOf(activity.value), live = true) } }
        compose.runOnIdle { activity.value = activity.value.copy(status = "completed", output = "failure output", exitCode = 2) }
        compose.onNodeWithText("failure output").assertDoesNotExist()
        compose.onNode(clickLabeled("Expand details")).performClick()
        compose.onNodeWithText("failure output").assertIsDisplayed()
        compose.onNodeWithText("exit 2").assertIsDisplayed()
    }

    @Test fun liveRunningEntryShowsTheLiveLabelAndHidesOnceTheRunIsNotLive() {
        val running = ToolActivity("command", "Run", kind = "command_execution", status = "running", input = "check")
        val live = mutableStateOf(true)
        compose.setContent { MaterialTheme { WorkGroup(listOf(running), live = live.value) } }
        compose.onNodeWithText(liveWorkLabel(running)).assertExists()
        compose.runOnIdle { live.value = false }
        compose.onNodeWithText(liveWorkLabel(running)).assertDoesNotExist()
    }

    @Test fun commandRowShowsItsLabelAndOpensTheFullCommand() {
        val read = ToolActivity("one", "Run", kind = "command_execution", status = "completed", input = "cd /x && cat notes.md", exitCode = 1)
        compose.setContent { MaterialTheme { WorkGroup(listOf(read)) } }
        compose.onNode(hasContentDescription("Ran cat, tool call failed")).assertExists()
        compose.onNode(clickLabeled("Expand details")).performClick()
        compose.onNodeWithText("$ cd /x && cat notes.md").assertIsDisplayed()
    }

    @Test fun runningCommandInAnOpenLiveGroupDoesNotReadAsDone() {
        val done = ToolActivity("one", "Run", kind = "command_execution", status = "completed", input = "make", exitCode = 0)
        val running = ToolActivity("two", "Run", kind = "command_execution", status = "running", input = "ls")
        compose.setContent { MaterialTheme { WorkGroup(listOf(done, running), live = true, initiallyExpanded = true) } }
        compose.onAllNodesWithText("Running ls").assertCountEquals(2)
        compose.onNodeWithText("Ran ls").assertDoesNotExist()
    }

    @Test fun failedGroupHeaderHasNoAutoExpansionAndDescribesTheFailure() {
        val first = ToolActivity("one", "Run", kind = "command_execution", status = "completed", input = "first", output = "first output", exitCode = 1)
        val second = ToolActivity("two", "Run", kind = "command_execution", status = "completed", input = "second", output = "second output", exitCode = 1)
        compose.setContent { MaterialTheme { WorkGroup(listOf(first, second)) } }
        compose.onNode(hasContentDescription("tool call failed", substring = true)).assertExists()
        compose.onNodeWithText("first output").assertDoesNotExist()
        compose.onNode(clickLabeled("Expand work details")).performClick()
        compose.onNodeWithText("first output").assertDoesNotExist()
        compose.onAllNodes(clickLabeled("Expand details")).assertCountEquals(2)
    }

    @Test fun staleRunningGroupSignalsUnknownOutcomeOnTheCollapsedHeader() {
        val done = ToolActivity("one", "Run", kind = "command_execution", status = "completed", input = "first", exitCode = 0)
        val stale = ToolActivity("two", "Run", kind = "command_execution", status = "running", input = "second")
        compose.setContent { MaterialTheme { WorkGroup(listOf(done, stale)) } }
        compose.onNodeWithText("Ran 2 commands · outcome unknown").assertExists()
        compose.onNode(hasContentDescription("Ran 2 commands, outcome unknown")).assertExists()
    }

    @Test fun liveRunningGroupHasNoUnknownOutcomeSignal() {
        val done = ToolActivity("one", "Run", kind = "command_execution", status = "completed", input = "first", exitCode = 0)
        val running = ToolActivity("two", "Run", kind = "command_execution", status = "running", input = "second")
        compose.setContent { MaterialTheme { WorkGroup(listOf(done, running), live = true) } }
        compose.onNode(hasContentDescription("outcome unknown", substring = true)).assertDoesNotExist()
        compose.onNodeWithText("outcome unknown", substring = true).assertDoesNotExist()
    }

    @Test fun staleRunningSingleEntryStillSignalsUnknownOutcome() {
        val stale = ToolActivity("two", "Run", kind = "command_execution", status = "running", input = "second")
        compose.setContent { MaterialTheme { WorkGroup(listOf(stale)) } }
        compose.onNodeWithText("· outcome unknown").assertExists()
    }

    @Test fun expandableRowsAnnounceStateAndKeepDiffStatsInTheirDescription() {
        val edit = ToolActivity("edit", "File change", kind = "file_change", status = "completed", fileName = "a.kt", diffStr = "--- a\n+++ b\n+one\n+two\n-three")
        compose.setContent { MaterialTheme { WorkGroup(listOf(edit)) } }
        val row = hasContentDescription("Changed 1 file, +2 −1")
        compose.onNode(row).assertExists()
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Collapsed")).assertExists()
        compose.onNode(clickLabeled("Expand details")).performClick()
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Expanded")).assertExists()
        compose.onNode(row).assertExists()
    }

    @Test fun groupHeaderAnnouncesExpandedState() {
        val first = ToolActivity("one", "Run", kind = "command_execution", status = "completed", input = "first", exitCode = 0)
        val second = ToolActivity("two", "Run", kind = "command_execution", status = "completed", input = "second", exitCode = 0)
        compose.setContent { MaterialTheme { WorkGroup(listOf(first, second)) } }
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Collapsed")).assertExists()
        compose.onNode(clickLabeled("Expand work details")).performClick()
        compose.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Collapsed")).assertCountEquals(2)
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Expanded")).assertExists()
    }

    @Test fun rowsWithoutDetailAnnounceNoState() {
        val plain = ToolActivity("plain", "Run", kind = "command_execution", status = "completed", exitCode = 0)
        compose.setContent { MaterialTheme { WorkGroup(listOf(plain)) } }
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.StateDescription)).assertCountEquals(0)
    }

    @Test fun entryDescriptionCombinesFailureStaleAndStats() {
        assertNull(entryDescription("Ran a", false, false, null))
        assertEquals("Ran a, tool call failed", entryDescription("Ran a", true, false, null))
        assertEquals("Ran a, outcome unknown", entryDescription("Ran a", false, true, null))
        assertEquals("a.kt, +3 −1", entryDescription("a.kt", false, false, 3 to 1))
        assertEquals("a.kt, tool call failed, outcome unknown, +3 −1", entryDescription("a.kt", true, true, 3 to 1))
    }

    @Test fun runningEntryThatCompletesReplacesItsCachedLabel() {
        val activity = mutableStateOf(ToolActivity("p", "mcp__t3-code__html_preview", kind = "dynamic_tool", status = "running"))
        compose.setContent { MaterialTheme { WorkGroup(listOf(activity.value), live = true) } }
        compose.onNodeWithText("Previewing an HTML page").assertExists()
        compose.runOnIdle { activity.value = activity.value.copy(status = "completed") }
        compose.onNodeWithText("Previewing an HTML page").assertDoesNotExist()
        compose.onNodeWithText("Previewed an HTML page").assertExists()
        compose.runOnIdle { activity.value = activity.value.copy(output = """{"isError":true}""") }
        compose.onNodeWithText("Previewed an HTML page").assertDoesNotExist()
        compose.onNodeWithText("Failed to preview an HTML page").assertExists()
        compose.onNode(hasContentDescription("Failed to preview an HTML page, tool call failed")).assertExists()
    }

    @Test fun rosterOnlyAgentRendersInlineAndOpensSheetUntilItSettles() {
        val agent = Subagent("a", "fixture", status = "running", driver = "codex", title = "Explore code")
        val state = mutableStateOf(ClientState(selectedThreadId = "fixture", subagents = listOf(agent)))
        var opened = false
        compose.setContent { MaterialTheme { Conversation(state.value, {}, {}, { _, _, _ -> }, onOpenAgents = { opened = true }) } }
        compose.onNode(clickLabeled("Open Explore code")).performClick()
        compose.runOnIdle { assertTrue(opened); state.value = state.value.copy(subagents = listOf(agent.copy(status = "completed"))) }
        compose.onNodeWithTag("subagent-row-a").assertDoesNotExist()
    }

    @Test fun activeTurnShowsWorkingHeaderInlineAgentAndWaitingRowInsteadOfWorkingFooter() {
        val agent = Subagent("s", "fixture", runId = "run", status = "running", driver = "claudeAgent", title = "Investigate crash", childThreadId = "child",
            progress = "Running ./gradlew lint")
        val state = ClientState(selectedThreadId = "fixture", activeRunId = "run", subagents = listOf(agent),
            messages = listOf(ConversationMessage("u", "user", "Why does lint crash?", ordinal = 1, runId = "run")),
            activities = listOf(ToolActivity("item", "Subagent", kind = "subagent", status = "running", runId = "run", ordinal = 2, subagentId = "s")))
        var openedThread: String? = null
        compose.setContent { MaterialTheme { Conversation(state, {}, {}, { _, _, _ -> }, onOpenThread = { openedThread = it }) } }
        compose.onNodeWithTag("working-header").assertExists()
        compose.onNodeWithText("Running gradlew").assertExists()
        compose.onNodeWithText("Waiting on a subagent").assertExists()
        compose.onNode(hasText("1 subagent")).assertDoesNotExist()
        compose.onNode(clickLabeled("Open Investigate crash")).performClick()
        compose.runOnIdle { assertEquals("child", openedThread) }
    }

    @Test fun draftWaitsForNewServerMessageAndNeverResendsOnReconnection() {
        val state = mutableStateOf(ClientState(selectedThreadId = "fixture", canWrite = true, connection = ConnectionStatus.Connected,
            messages = listOf(ConversationMessage("old", "user", "Hello"))))
        val sends = mutableListOf<String>()
        compose.setContent { MaterialTheme { Conversation(state.value, { sends += it }, {}, { _, _, _ -> }) } }
        compose.onNodeWithText("Reply…").performTextInput("Hello")
        compose.onNodeWithContentDescription("Send message").performClick()
        compose.onNodeWithContentDescription("Send message").assertIsNotEnabled()
        compose.runOnIdle { state.value = state.value.copy(connection = ConnectionStatus.Disconnected, canWrite = false) }
        compose.runOnIdle { state.value = state.value.copy(connection = ConnectionStatus.Connected, canWrite = true) }
        compose.onNodeWithContentDescription("Send message").assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals(listOf("Hello"), sends)
            state.value = state.value.copy(messages = state.value.messages + ConversationMessage("new", "user", "Hello"))
        }
        compose.onNode(hasSetTextAction()).assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
    }

    @Test fun backArrowBadgesOtherWaitingThreadsAndNamesThemForAccessibility() {
        val count = mutableStateOf(2)
        compose.setContent { MaterialTheme { Conversation(ClientState(selectedThreadId = "fixture"), {}, {}, { _, _, _ -> }, onBack = {}, otherNeedsYou = count.value) } }
        compose.onNodeWithContentDescription("Back to threads, 2 threads need you").assertExists()
        count.value = 0
        compose.onNodeWithContentDescription("Back to threads").assertExists()
        compose.onNodeWithContentDescription("Back to threads, 2 threads need you").assertDoesNotExist()
    }

    @Test fun noBackArrowMeansNoBadgeOnWideLayouts() {
        compose.setContent { MaterialTheme { Conversation(ClientState(selectedThreadId = "fixture"), {}, {}, { _, _, _ -> }, onBack = null, otherNeedsYou = 2) } }
        compose.onNodeWithContentDescription("Back to threads, 2 threads need you").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back to threads").assertDoesNotExist()
    }

    @Test fun disconnectedConversationDisablesApprovalAndSendButRetainsDraftEditing() {
        compose.setContent { MaterialTheme { Conversation(ClientState(selectedThreadId = "fixture", requests = listOf(RuntimeRequest("approval", "Run fixture command"))), {}, {}, { _, _, _ -> }) } }
        compose.onNodeWithText("Reply…").performTextInput("Draft")
        compose.onNodeWithContentDescription("Send message").assertIsNotEnabled()
        compose.onNodeWithText("Allow").assertIsNotEnabled()
        compose.onNodeWithText("Deny").assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).assertTextEquals("Draft")
    }

    @Test fun pendingQuestionsAreAnsweredFromTheComposerAndTheDraftComesBack() {
        val request = RuntimeRequest("ask", "Before I tag", questions = listOf(Question("name", "Release name?"), Question("branch", "Which branch?", options = listOf("main", "dev"))))
        val requests = mutableStateOf(listOf(request))
        val sent = mutableListOf<String>()
        val answers = mutableListOf<Triple<String, Map<String, List<String>>, Map<String, String>>>()
        compose.setContent { MaterialTheme { Conversation(ClientState(selectedThreadId = "fixture", canWrite = true, connection = ConnectionStatus.Connected, requests = requests.value),
            { sent += it }, {}, { _, _, _ -> }, answer = { id, chosen, typed -> answers += Triple(id, chosen, typed) }) } }
        compose.onNodeWithContentDescription("Next").assertIsNotEnabled()
        compose.onNodeWithText("Type your answer").performTextInput(" Trefoil 1.0 ")
        compose.onNodeWithContentDescription("Next").assertIsEnabled().performClick()
        compose.onNodeWithText("Your answer: Trefoil 1.0").assertExists()
        compose.onNodeWithContentDescription("Answer").assertIsNotEnabled()
        compose.onNodeWithText("dev").performClick()
        compose.onNodeWithContentDescription("Answer").assertIsEnabled().performClick()
        assertEquals(listOf(Triple("ask", mapOf("branch" to listOf("dev")), mapOf("name" to "Trefoil 1.0"))), answers)
        assertTrue(sent.isEmpty())
        // Held: a second tap sends nothing more.
        compose.onNodeWithContentDescription("Answer").assertIsNotEnabled()
        requests.value = emptyList()
        compose.onNodeWithText("Reply…").assertExists()
        compose.onNodeWithContentDescription("Send message").assertExists()
    }

    /** A reply draft store for one thread: [stored] is what is persisted. */
    private class ReplyDraft(initial: String) {
        val key = ComposerDraftKey.Reply("env", "fixture")
        var stored by mutableStateOf(initial)
        fun ui(loaded: Boolean = true) = ComposerDraftUi(get = { if (loaded && it == key && stored.isNotEmpty()) ComposerDraft(key, stored, updatedAtMillis = 1) else null },
            updateText = { k, text -> check(loaded && k == key); stored = text }, loaded = loaded)
    }
    private val fixtureEnvironment = SavedEnvironment("env", "E", "https://e.test", "t")
    private fun asking(vararg questions: Question) = ClientState(environment = fixtureEnvironment, selectedThreadId = "fixture", canWrite = true, connection = ConnectionStatus.Connected,
        requests = listOf(RuntimeRequest("ask", "Before I tag", questions = questions.toList())))

    @Test fun anOptionTappedOverATypedAnswerMovesItBehindTheDraft() {
        val draft = ReplyDraft("Unsent reply")
        val state = mutableStateOf(asking(Question("checks", "Which checks?", options = listOf("lint", "tests"), multiple = true), Question("branch", "Which branch?", options = listOf("main", "dev"))))
        compose.setContent { MaterialTheme { Conversation(state.value, {}, {}, { _, _, _ -> }, composerDrafts = draft.ui()) } }
        compose.onNode(hasSetTextAction()).performTextInput(" all of them ")
        compose.onNodeWithText("lint").performClick()
        compose.runOnIdle { assertEquals("Unsent reply\n\nall of them", draft.stored) }
        // The next option of the multi-choice question has nothing left to move; a blank answer moves nothing.
        compose.onNodeWithText("tests").performClick()
        compose.onNodeWithContentDescription("Next").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("  ")
        compose.onNodeWithText("dev").performClick()
        compose.runOnIdle { assertEquals("Unsent reply\n\nall of them", draft.stored); state.value = state.value.copy(requests = emptyList()) }
        compose.onNode(hasSetTextAction()).assertTextContains("Unsent reply\n\nall of them")
    }

    @Test fun aQuestionThatClosesUnansweredReturnsItsTypedAnswersOnce() {
        val draft = ReplyDraft("Unsent reply")
        val open = asking(Question("name", "Name?"), Question("note", "Note?"))
        val state = mutableStateOf(open)
        compose.setContent { MaterialTheme { Conversation(state.value, {}, {}, { _, _, _ -> }, composerDrafts = draft.ui()) } }
        compose.onNode(hasSetTextAction()).performTextInput(" Trefoil ")
        compose.onNodeWithContentDescription("Next").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("ship it")
        // Missing from the list is not closed: the thread may be loading.
        compose.runOnIdle { state.value = open.copy(requests = emptyList()) }
        compose.runOnIdle { assertEquals("Unsent reply", draft.stored); state.value = open }
        compose.runOnIdle { state.value = open.copy(requests = emptyList(), unansweredRequestIds = setOf("ask", "older")) }
        compose.onNode(hasSetTextAction()).assertTextContains("Unsent reply\n\nTrefoil\n\nship it")
        compose.runOnIdle { assertEquals("Unsent reply\n\nTrefoil\n\nship it", draft.stored) }
        // A reload repeats the closed request.
        compose.runOnIdle { state.value = open.copy(requests = emptyList()) }
        compose.runOnIdle { state.value = open.copy(requests = emptyList(), unansweredRequestIds = setOf("ask")) }
        compose.runOnIdle { assertEquals("Unsent reply\n\nTrefoil\n\nship it", draft.stored) }
    }

    @Test fun anAnswerSentToAQuestionThatClosedUnansweredComesBack() = assertEquals("Trefoil", draftAfterSentAnswer(unanswered = setOf("ask")))
    @Test fun anAnsweredQuestionLeavesTheDraftAlone() = assertEquals("", draftAfterSentAnswer(unanswered = emptySet()))
    private fun draftAfterSentAnswer(unanswered: Set<String>): String {
        val draft = ReplyDraft("")
        val answers = mutableListOf<Map<String, String>>()
        val state = mutableStateOf(asking(Question("name", "Name?")))
        compose.setContent { MaterialTheme { Conversation(state.value, {}, {}, { _, _, _ -> }, composerDrafts = draft.ui(), answer = { _, _, typed -> answers += typed }) } }
        compose.onNode(hasSetTextAction()).performTextInput("Trefoil")
        compose.onNodeWithContentDescription("Answer").performClick()
        compose.runOnIdle {
            assertEquals(listOf(mapOf("name" to "Trefoil")), answers)
            state.value = state.value.copy(requests = emptyList(), unansweredRequestIds = unanswered)
        }
        return compose.runOnIdle { draft.stored }
    }

    @Test fun anotherThreadsTypedAnswerStaysPutWhenThisOnesQuestionCloses() {
        val drafts = mutableStateMapOf<ComposerDraftKey, String>()
        val ui = ComposerDraftUi(get = { key -> drafts[key]?.let { ComposerDraft(key, it, updatedAtMillis = 1) } }, updateText = { key, text -> drafts[key] = text }, loaded = true)
        val first = asking(Question("name", "Name?"))
        val second = first.copy(selectedThreadId = "other", requests = emptyList())
        val state = mutableStateOf(first)
        compose.setContent { MaterialTheme {
            val holder = rememberSaveableStateHolder()
            holder.SaveableStateProvider(state.value.selectedThreadId!!) { Conversation(state.value, {}, {}, { _, _, _ -> }, composerDrafts = ui) }
        } }
        compose.onNode(hasSetTextAction()).performTextInput("Trefoil")
        compose.runOnIdle { state.value = second.copy(unansweredRequestIds = setOf("else")) }
        compose.runOnIdle { assertTrue(drafts.values.all { it.isEmpty() }); state.value = first.copy(requests = emptyList(), unansweredRequestIds = setOf("ask")) }
        compose.runOnIdle { assertEquals("Trefoil", drafts[ComposerDraftKey.Reply("env", "fixture")]); assertTrue(drafts[ComposerDraftKey.Reply("env", "other")].isNullOrEmpty()) }
    }

    @Test fun aQuickReplyKeepsTheTypedAnswerAsTheDraft() {
        val draft = ReplyDraft("")
        val answers = mutableListOf<Pair<Map<String, List<String>>, Map<String, String>>>()
        compose.setContent { MaterialTheme { Conversation(asking(Question("q", "Pick one", options = listOf("Unit", "All"))), {}, {}, { _, _, _ -> }, composerDrafts = draft.ui(), answer = { _, chosen, typed -> answers += chosen to typed }) } }
        compose.onNode(hasSetTextAction()).performTextInput("only the slow ones")
        compose.onNodeWithText("Unit").performClick()
        compose.runOnIdle {
            assertEquals(listOf(mapOf("q" to listOf("Unit")) to emptyMap<String, String>()), answers)
            assertEquals("only the slow ones", draft.stored)
        }
    }

    @Test fun aDisplacedAnswerWaitsForTheStoredDraftAndForRoom() {
        val draft = ReplyDraft("Stored reply")
        val loaded = mutableStateOf(false)
        val state = mutableStateOf(asking(Question("q", "Which branch?", options = listOf("main", "dev")), Question("n", "Name?")))
        compose.setContent { MaterialTheme { Conversation(state.value, {}, {}, { _, _, _ -> }, composerDrafts = draft.ui(loaded.value)) } }
        compose.onNode(hasSetTextAction()).performTextInput("my own")
        compose.onNodeWithText("dev").performClick()
        compose.runOnIdle { assertEquals("Stored reply", draft.stored); loaded.value = true }
        compose.runOnIdle { assertEquals("Stored reply\n\nmy own", draft.stored) }
    }

    @Test fun aDisplacedAnswerThatDoesNotFitIsKeptUntilTheDraftIsShorter() {
        val full = "x".repeat(ComposerDraftStore.MAX_TEXT)
        val draft = ReplyDraft(full)
        val state = mutableStateOf(asking(Question("q", "Which branch?", options = listOf("main", "dev")), Question("n", "Name?")))
        compose.setContent { MaterialTheme { Conversation(state.value, {}, {}, { _, _, _ -> }, composerDrafts = draft.ui()) } }
        compose.onNode(hasSetTextAction()).performTextInput("my own")
        compose.onNodeWithText("dev").performClick()
        compose.onNodeWithText(ANSWER_DRAFT_FULL_NOTICE).assertExists()
        compose.runOnIdle { assertEquals(full, draft.stored); state.value = state.value.copy(requests = emptyList()) }
        compose.onNode(hasSetTextAction()).performTextReplacement("short")
        compose.runOnIdle { assertEquals("short\n\nmy own", draft.stored) }
    }

    @Test fun aDisplacedAnswerStaysWhenTheMessageInFlightIsAccepted() {
        val draft = ReplyDraft("")
        val idle = asking().copy(requests = emptyList())
        val state = mutableStateOf(idle)
        val sent = mutableListOf<ComposerSubmission>()
        val outcomes = mutableStateOf(emptyMap<String, SendOutcome>())
        compose.setContent { MaterialTheme { Conversation(state.value, {}, {}, { _, _, _ -> }, composerDrafts = draft.ui(), submitMessage = { submission, _ -> sent += submission },
            sendOutcomes = outcomes.value, sendsInFlight = sent.mapTo(HashSet()) { it.id }) } }
        compose.onNode(hasSetTextAction()).performTextInput("the message")
        compose.onNodeWithContentDescription("Send message").performClick()
        compose.runOnIdle { state.value = asking(Question("q", "Which branch?", options = listOf("main", "dev")), Question("n", "Name?")) }
        compose.onNode(hasSetTextAction()).performTextInput("my own")
        compose.onNodeWithText("dev").performClick()
        compose.runOnIdle { assertEquals("Kept with the message until its outcome is known", "the message\n\nmy own", draft.stored); outcomes.value = mapOf(sent.single().id to SendOutcome.Accepted) }
        compose.runOnIdle { assertEquals("my own", draft.stored) }
    }

    /** A sent "the message", still in flight; [match] shows another client's identical message, [answer] displaces a typed answer. */
    private inner class InFlight {
        val draft = ReplyDraft("")
        val state = mutableStateOf(asking().copy(requests = emptyList()))
        val sent = mutableListOf<ComposerSubmission>()
        val outcomes = mutableStateOf(emptyMap<String, SendOutcome>())
        init {
            compose.setContent { MaterialTheme { Conversation(state.value, {}, {}, { _, _, _ -> }, composerDrafts = draft.ui(), submitMessage = { submission, _ -> sent += submission },
                sendOutcomes = outcomes.value, sendsInFlight = sent.mapTo(HashSet()) { it.id }) } }
            compose.onNode(hasSetTextAction()).performTextInput("the message")
            compose.onNodeWithContentDescription("Send message").performClick()
        }
        fun match() = compose.runOnIdle { state.value = state.value.copy(queuedMessages = listOf(QueuedMessage("other", "other-msg", "the message"))) }
        fun answer() {
            compose.runOnIdle { state.value = state.value.copy(requests = asking(Question("q", "Which branch?", options = listOf("main", "dev")), Question("n", "Name?")).requests) }
            compose.onNode(hasSetTextAction()).performTextInput("my own")
            compose.onNodeWithText("dev").performClick()
            compose.runOnIdle { state.value = state.value.copy(requests = emptyList()) }
        }
        fun settle(outcome: SendOutcome) = compose.runOnIdle { outcomes.value = mapOf(sent.last().id to outcome) }
        fun shows(text: String) = compose.onNode(hasSetTextAction()).assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString(text)))
        fun stored(text: String) = compose.runOnIdle { assertEquals(text, draft.stored) }
    }

    @Test fun aMatchFromAnotherClientKeepsTheSentTextStoredUntilTheSendFails() {
        val f = InFlight(); f.answer(); f.match()
        f.shows("my own"); f.stored("the message\n\nmy own")
        f.settle(SendOutcome.Failed)
        f.shows("the message\n\nmy own"); f.stored("the message\n\nmy own")
    }

    @Test fun anAnswerDisplacedAfterThatMatchKeepsTheSentTextStoredToo() {
        val f = InFlight(); f.match(); f.answer()
        f.shows("my own"); f.stored("the message\n\nmy own")
        f.settle(SendOutcome.Failed)
        f.shows("the message\n\nmy own"); f.stored("the message\n\nmy own")
    }

    @Test fun afterThatMatchAnAcceptedSendLeavesOnlyTheAnswerStored() {
        val f = InFlight(); f.answer(); f.match()
        f.settle(SendOutcome.Accepted)
        f.shows("my own"); f.stored("my own")
    }

    @Test fun sendingTheAnswerAfterThatMatchStoresJustWhatIsSent() {
        val f = InFlight(); f.answer(); f.match()
        compose.onNode(hasContentDescription("Send message") or hasContentDescription("Queue message")).performClick()
        assertEquals(2, f.sent.size)
        f.stored("my own")
    }

    @Test fun anAnswerDisplacedBeforeTheDraftsLoadedIsStoredWhenTheThreadWasLeft() {
        val key = ComposerDraftKey.Reply("env", "fixture")
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val disk = object : ComposerDraftPersistence {
            var json: String? = null; var gate = CompletableDeferred(Unit)
            override suspend fun load(): String? { gate.await(); return json }
            override suspend fun save(json: String?) { this.json = json }
        }
        runBlocking { ComposerDraftStore(disk, scope).run { awaitLoaded(); updateText(key, "Stored reply"); flush() } }
        for (left in listOf(true, false)) {
            disk.gate = CompletableDeferred()
            val store = ComposerDraftStore(disk, scope)
            val waiting = WaitingAnswers(store, scope)
            waiting.show(key); waiting.add(key, listOf("my own"))
            if (left) waiting.leave(key, store = true)
            disk.gate.complete(Unit)
            assertEquals("Stored once the composer is gone, else left to it", if (left) "Stored reply\n\nmy own" else "Stored reply", store.get(key)?.text)
            assertEquals(if (left) emptyList<String>() else listOf("my own"), waiting.take(key))
        }
        scope.cancel()
    }

    @Test fun leavingAndReturningBeforeTheDraftsLoadedKeepsTheAnswerOnce() {
        val key = ComposerDraftKey.Reply("env", "fixture")
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val gate = CompletableDeferred<Unit>()
        val store = ComposerDraftStore(object : ComposerDraftPersistence {
            override suspend fun load(): String? { gate.await(); return null }
            override suspend fun save(json: String?) {}
        }, scope)
        val waiting = WaitingAnswers(store, scope)
        val loaded = mutableStateOf(false); val shown = mutableStateOf(true)
        val state = asking(Question("q", "Which branch?", options = listOf("main", "dev")), Question("n", "Name?"))
        compose.setContent { MaterialTheme {
            val holder = rememberSaveableStateHolder()
            if (shown.value) holder.SaveableStateProvider("fixture") { Conversation(state, {}, {}, { _, _, _ -> },
                composerDrafts = ComposerDraftUi(get = store::get, updateText = store::updateText, loaded = loaded.value, waitingAnswers = waiting)) }
        } }
        compose.onNode(hasSetTextAction()).performTextInput("my own")
        compose.onNodeWithText("dev").performClick()
        compose.runOnIdle { shown.value = false }
        compose.runOnIdle { shown.value = true }
        compose.runOnIdle { gate.complete(Unit); loaded.value = true }
        compose.runOnIdle { assertEquals("my own", store.get(key)?.text) }
        compose.runOnIdle { shown.value = false }
        compose.runOnIdle { assertEquals("my own", store.get(key)?.text) }
        scope.cancel()
    }

    @Test fun quickRepliesSendOnceThroughTheAnswerPathAndLeaveOtherApprovalsAlone() {
        val choice = RuntimeRequest("pick", "Which suite?", questions = listOf(Question("q", "Pick one", options = listOf("Unit", "All"))))
        val approval = RuntimeRequest("approval", "Run fixture command")
        val pending = mutableStateOf(emptySet<String>())
        val answers = mutableListOf<Pair<String, Map<String, List<String>>>>()
        val responds = mutableListOf<String>()
        compose.setContent { MaterialTheme { Conversation(ClientState(selectedThreadId = "fixture", canWrite = true, connection = ConnectionStatus.Connected, requests = listOf(choice, approval)),
            {}, {}, { id, _, _ -> responds += id }, answer = { id, chosen, _ -> answers += id to chosen }, answersPending = pending.value) } }
        compose.onNodeWithText("Unit").performClick()
        compose.onNodeWithText("All").performClick()
        assertEquals(listOf("pick" to mapOf("q" to listOf("Unit"))), answers)
        assertTrue(responds.isEmpty())
        // The view model takes the hold over; the unrelated approval stays usable.
        pending.value = setOf("pick")
        compose.onNodeWithText("All").assertIsNotEnabled()
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Allow"))
        compose.onNodeWithText("Allow").assertIsEnabled()
        // A failure frees it at once.
        pending.value = emptySet()
        compose.onNodeWithText("All").assertIsEnabled().performClick()
        assertEquals("All", answers.last().second["q"]?.single())
    }

    @Test fun completedResponseDisclosureKeepsFinalAnswerAndRevealsIntermediateWork() {
        val state = ClientState(selectedThreadId = "fixture", messages = listOf(
            ConversationMessage("c", "assistant", "Checking the fixture", runId = "r", ordinal = 0),
            ConversationMessage("a", "assistant", "The result is ready", runId = "r", ordinal = 2)),
            activities = listOf(ToolActivity("t", "Read file", "fixture.txt", status = "completed", runId = "r", ordinal = 1)))
        compose.setContent { MaterialTheme { Conversation(state, {}, {}, { _, _, _ -> }) } }
        compose.onNodeWithText("The result is ready").assertExists()
        compose.onNodeWithText("Checking the fixture").assertDoesNotExist()
        compose.onNodeWithContentDescription("Expand completed work").performClick()
        compose.onNodeWithText("Checking the fixture").assertExists()
        compose.onNodeWithText(singleWorkLabel(ToolActivity("t", "Read file", "fixture.txt", status = "completed", runId = "r", ordinal = 1))).assertExists()
        compose.onNodeWithContentDescription("Collapse completed work").performClick()
        compose.onNodeWithText("Checking the fixture").assertDoesNotExist()
        compose.onNodeWithText("The result is ready").assertExists()
    }

    @Test fun aCodexQuestionShowsWithoutItsMarkersAndCopiesAsWritten() {
        val text = "I recommend weekly.\n:::question_for_user{recommend=1}\n\nHow often?\n\n:::"
        var clipboard: androidx.compose.ui.platform.ClipboardManager? = null
        compose.setContent { clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
            MaterialTheme { Conversation(ClientState(selectedThreadId = "fixture", messages = listOf(ConversationMessage("a", "assistant", text, ordinal = 0))), {}, {}, { _, _, _ -> }) } }
        compose.onNodeWithText("How often?", substring = true).assertExists()
        compose.onAllNodesWithText(":::", substring = true).assertCountEquals(0)
        compose.onNodeWithContentDescription("Copy response").performClick()
        compose.runOnIdle { assertEquals(text, clipboard?.getText()?.text) }
    }

    @Test fun failedCommandShowsItsInputOutputAndExitCodeOnceOpened() {
        compose.setContent { MaterialTheme { Conversation(ClientState(selectedThreadId = "fixture", activities = listOf(
            ToolActivity("command", "Run checks", kind = "command_execution", status = "completed", input = "./fixture-check", output = "Fixture failed", exitCode = 2))), {}, {}, { _, _, _ -> }) } }
        compose.onNodeWithText("$ ./fixture-check").assertDoesNotExist()
        compose.onNode(clickLabeled("Expand details")).performClick()
        compose.onNodeWithText("$ ./fixture-check").assertExists()
        compose.onNodeWithText("Fixture failed").assertExists()
        compose.onNodeWithText("exit 2").assertExists()
        compose.onNodeWithContentDescription("Copy activity").assertExists()
    }

    @Test fun omittedOutputLoadsOnlyOnExplicitConnectedRequest() {
        val state = mutableStateOf(ClientState(selectedThreadId = "fixture", canWrite = false, canRead = false, connection = ConnectionStatus.Connected,
            activities = listOf(ToolActivity("command", "Run checks", kind = "command_execution", status = "completed", input = "./fixture-check", outputOmitted = true))))
        val loads = mutableListOf<String>()
        compose.setContent { MaterialTheme { Conversation(state.value, {}, {}, { _, _, _ -> }, onLoadActivity = { loads += it }) } }
        compose.onNode(clickLabeled("Expand details")).performClick()
        // Connected but the projection is stale (not readable): no detail read.
        compose.onNodeWithText("Load output").assertIsNotEnabled()
        compose.runOnIdle { assertTrue(loads.isEmpty()); state.value = state.value.copy(canRead = true) }
        compose.onNodeWithText("Load output").performClick()
        compose.runOnIdle {
            assertEquals(listOf("command"), loads)
            state.value = state.value.copy(activities = state.value.activities.map { it.copy(outputOmitted = false, output = "Hydrated fixture") })
        }
        compose.onNodeWithText("Hydrated fixture").assertExists()
        compose.onNodeWithText("Load output").assertDoesNotExist()
        compose.runOnIdle { state.value = state.value.copy(connection = ConnectionStatus.Disconnected, canWrite = false, activities = state.value.activities.map { it.copy(outputOmitted = true, output = null) }) }
        compose.onNodeWithText("Load output").assertIsNotEnabled()
        compose.runOnIdle { assertEquals(listOf("command"), loads) }
    }

    @Test fun expiredOutputSaysSoWithoutALoadButton() {
        compose.setContent { MaterialTheme { Conversation(ClientState(selectedThreadId = "fixture", canRead = true, connection = ConnectionStatus.Connected, activities = listOf(
            ToolActivity("tool", "Search", kind = "dynamic_tool", status = "completed", input = "fixture query", outputOmitted = true, outputExpired = true))), {}, {}, { _, _, _ -> }) } }
        compose.onNode(clickLabeled("Expand details")).performClick()
        compose.onNodeWithText("fixture query").assertExists()
        compose.onNodeWithText("Output is no longer available.").assertExists()
        compose.onNodeWithText("Load output").assertDoesNotExist()
    }

    @Test fun expiredOutputNextToAShortenedBodySaysOnlyTheFullOneIsGone() {
        compose.setContent { MaterialTheme { Conversation(ClientState(selectedThreadId = "fixture", canRead = true, connection = ConnectionStatus.Connected, activities = listOf(
            ToolActivity("tool", "Search", kind = "dynamic_tool", status = "completed", input = "fixture query", output = "short body", outputExpired = true))), {}, {}, { _, _, _ -> }) } }
        compose.onNode(clickLabeled("Expand details")).performClick()
        compose.onNodeWithText("short body").assertExists()
        compose.onNodeWithText("Full output is no longer available.").assertExists()
    }

    @Test fun structuredCommandDetailsDoNotRepeatTheLegacyAggregate() {
        compose.setContent { MaterialTheme { Conversation(ClientState(selectedThreadId = "fixture", activities = listOf(
            ToolActivity("command", "Run checks", detail = "./fixture-check\n\nfixture-output", kind = "command_execution", status = "completed", input = "./fixture-check", output = "fixture-output", exitCode = 0))), {}, {}, { _, _, _ -> }) } }
        compose.onNode(clickLabeled("Expand details")).performClick()
        compose.onAllNodesWithText("fixture-output", substring = true).assertCountEquals(1)
        compose.onNodeWithText("$ ./fixture-check").assertExists()
        compose.onNodeWithText("exit 0").assertDoesNotExist()
    }

    @Test fun requestsRemainVisibleBesideCompletedWork() {
        compose.setContent { MaterialTheme { Conversation(ClientState(selectedThreadId = "fixture", canWrite = true,
            messages = listOf(ConversationMessage("a", "assistant", "Ready", runId = "r", ordinal = 1)),
            activities = listOf(ToolActivity("t", "Read file", status = "completed", runId = "r", ordinal = 0)),
            requests = listOf(RuntimeRequest("approval", "Review the next command"))), {}, {}, { _, _, _ -> }) } }
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        compose.onNodeWithContentDescription("Expand completed work").assertExists()
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Review the next command"))
        compose.onNodeWithText("Review the next command").assertExists()
        compose.onNodeWithText("Allow").assertIsEnabled()
    }

    @Test fun navigatingAwayRestoresDraftAndExpandedWorkWithinTheThreadStateProvider() {
        val selected = mutableStateOf("a")
        compose.setContent {
            val holder = rememberSaveableStateHolder()
            MaterialTheme {
                holder.SaveableStateProvider(selected.value) {
                    Conversation(ClientState(selectedThreadId = selected.value,
                        activities = listOf(ToolActivity("tool", "Read file", status = "completed", output = "fixture output"))), {}, {}, { _, _, _ -> })
                }
            }
        }
        compose.onNodeWithText("Reply…").performTextInput("Keep my draft")
        compose.onNode(clickLabeled("Expand details")).performClick()
        compose.runOnIdle { selected.value = "b" }
        compose.onNode(hasSetTextAction()).assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
        compose.onNodeWithText("fixture output").assertDoesNotExist()
        compose.runOnIdle { selected.value = "a" }
        compose.onNode(hasSetTextAction()).assertTextEquals("Keep my draft")
        compose.onNodeWithText("fixture output").assertExists()
    }

    @Test fun activityDetailsAreCollapsedUntilExpanded() {
        compose.setContent { MaterialTheme { Conversation(ClientState(selectedThreadId = "fixture", activities = listOf(ToolActivity("read", "Read file", status = "completed", output = "fixture output"))), {}, {}, { _, _, _ -> }) } }
        compose.onNodeWithText("fixture output").assertDoesNotExist()
        compose.onNode(clickLabeled("Expand details")).performClick()
        compose.onNodeWithText("fixture output").assertExists()
    }

    @Test fun activityWithoutDetailHasNoExpandControl() {
        val empty = ToolActivity("empty", "Read file", status = "completed")
        compose.setContent { MaterialTheme { WorkGroup(listOf(empty)) } }
        compose.onNodeWithText(singleWorkLabel(empty)).assertExists()
        compose.onNode(clickLabeled("Expand details")).assertDoesNotExist()
    }

    @Test fun completedCommandsStartCollapsedAndExpandOnClick() {
        val first = ToolActivity("one", "Run", kind = "command_execution", status = "completed", input = "first", output = "first output")
        val second = ToolActivity("two", "Run", kind = "command_execution", status = "completed", input = "second", output = "second output")
        compose.setContent { MaterialTheme { WorkGroup(listOf(first, second)) } }
        compose.onNodeWithText(workEntryLabel(first)).assertDoesNotExist()
        compose.onNode(clickLabeled("Expand work details")).performClick()
        compose.onNodeWithText(workEntryLabel(first)).assertExists()
        compose.onNodeWithText(workEntryLabel(second)).assertExists()
        compose.onNodeWithText("first output").assertDoesNotExist()
        compose.onAllNodes(clickLabeled("Expand details"))[0].performClick()
        compose.onNodeWithText("first output").assertExists()
    }

    private val longThread = ClientState(selectedThreadId = "fixture", canWrite = true, connection = ConnectionStatus.Connected,
        messages = (1..30).map { ConversationMessage("m$it", if (it % 2 == 0) "assistant" else "user", "Fixture message $it") })

    /** Shrinking the host stands in for the keyboard opening: both reduce the list viewport (Robolectric windows are 470dp tall). */
    private fun shrinkableConversation(): androidx.compose.runtime.MutableState<Int> {
        val height = mutableStateOf(460)
        compose.setContent { TrefoilTheme { Box(Modifier.width(390.dp).height(height.value.dp)) { Conversation(longThread, {}, {}, { _, _, _ -> }) } } }
        return height
    }

    private fun scrollRange() = compose.onNode(hasScrollToIndexAction()).fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
    private fun atEnd() = scrollRange().let { it.value() >= it.maxValue() }

    @Test fun keyboardOpeningKeepsLatestMessageVisibleWhenFollowingTheBottom() {
        val height = shrinkableConversation()
        compose.waitForIdle()
        assertTrue(atEnd())
        compose.onNodeWithText("Reply…").performClick()
        compose.runOnIdle { height.value = 300 }
        compose.waitForIdle()
        assertTrue("list should stay pinned to the latest message", atEnd())
        compose.onNodeWithText("Fixture message 30").assertIsDisplayed()
        compose.onNodeWithText("Latest").assertDoesNotExist()
    }

    @Test fun keyboardOpeningKeepsScrolledPositionWhenReadingHistory() {
        val height = shrinkableConversation()
        compose.onNode(hasScrollToIndexAction()).performTouchInput { swipeDown(startY = top + 50f, endY = bottom - 50f) }
        compose.waitForIdle()
        assertFalse(atEnd())
        val before = scrollRange().value()
        compose.onNodeWithText("Reply…").performClick()
        compose.runOnIdle { height.value = 300 }
        compose.waitForIdle()
        assertEquals(before, scrollRange().value())
        compose.onNodeWithText("Latest").assertIsDisplayed()
    }

    @Test fun stopStaysEnabledThroughBriefRefreshGapsButNotThroughOutages() {
        val live = ClientState(selectedThreadId = "fixture", canWrite = true, canRead = true, canWriteThreads = true, connection = ConnectionStatus.Connected,
            activeRunId = "run", canStop = true, messages = listOf(ConversationMessage("m", "assistant", "Working")))
        val state = mutableStateOf(live)
        compose.mainClock.autoAdvance = false
        compose.setContent { MaterialTheme { Conversation(state.value, {}, {}, { _, _, _ -> }) } }
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithContentDescription("Stop").assertIsEnabled()
        // An agent event: the projection refetches for a moment while the connection stays healthy.
        state.value = live.copy(canWrite = false, canRead = false); compose.mainClock.advanceTimeBy(300)
        compose.onNodeWithContentDescription("Stop").assertIsEnabled()
        compose.onNodeWithText("Read only · reconnect to continue").assertDoesNotExist()
        state.value = live; compose.mainClock.advanceTimeBy(300)
        compose.onNodeWithContentDescription("Stop").assertIsEnabled()
        // A refresh that never lands eventually reads as stale.
        state.value = live.copy(canWrite = false, canRead = false); compose.mainClock.advanceTimeBy(2_000)
        compose.onNodeWithContentDescription("Stop").assertIsNotEnabled()
        // A real outage disables immediately.
        state.value = live; compose.mainClock.advanceTimeBy(100)
        compose.onNodeWithContentDescription("Stop").assertIsEnabled()
        state.value = live.copy(canWrite = false, canRead = false, canWriteThreads = false, connection = ConnectionStatus.Reconnecting); compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithContentDescription("Stop").assertIsNotEnabled()
    }

    @Test fun htmlRenderEntryReachesCardAsOwnRow() {
        val render = HtmlRenderReference("attachment-1", "Chart", 300)
        val state = ClientState(
            connection = ConnectionStatus.Connected, canWrite = true,
            projects = listOf(Project("p", "backend")), threads = listOf(ThreadSummary("t", "p", "Thread")), selectedThreadId = "t",
            messages = listOf(ConversationMessage("u", "user", "Draw", runId = "r", ordinal = 0), ConversationMessage("a", "assistant", "Done", runId = "r", ordinal = 3)),
            activities = listOf(
                ToolActivity("t1", "Read", kind = "file_read", status = "completed", runId = "r", ordinal = 1),
                ToolActivity("h", "mcp__t3-code__html_render", kind = "dynamic_tool", status = "completed", runId = "r", ordinal = 2, htmlRender = render)),
            runs = listOf(ConversationRun("r", "completed", completedAt = "2026-11-06T10:00:00Z")))
        compose.setContent { TrefoilTheme(darkTheme = true) { Box(Modifier.width(390.dp).height(844.dp)) { Conversation(state, {}, {}, { _, _, _ -> }, onBack = {}) } } }
        compose.onNodeWithTag("html-render:h").assertExists()
        compose.onAllNodesWithTag("html-render:h").assertCountEquals(1)
    }

    private val runningThread get() = ClientState(selectedThreadId = "fixture", canWrite = true, connection = ConnectionStatus.Connected, activeRunId = "run", canStop = true,
        environment = SavedEnvironment("env", "Env", "https://e.test", "t"),
        messages = listOf(ConversationMessage("old", "user", "Start", runId = "run")))

    private class Sent { val submissions = mutableListOf<Pair<ComposerSubmission, FollowUpMode?>>() }

    @Test fun queuedFollowUpClearsTheConfirmationWaitWithoutATimelineMessage() {
        val state = mutableStateOf(runningThread.copy(canSteer = true))
        val sent = Sent()
        compose.setContent { MaterialTheme { Conversation(state.value, {}, {}, { _, _, _ -> }, submitMessage = { s, m -> sent.submissions += s to m }) } }
        compose.onNodeWithText("Steer or queue a message…").performTextInput("Then open the PR.")
        compose.onNodeWithContentDescription("Steer message").performClick()
        compose.onNodeWithText("Waiting for server confirmation…").assertExists()
        compose.runOnIdle {
            assertEquals(listOf("Then open the PR." to FollowUpMode.Steer), sent.submissions.map { it.first.text to it.second })
            state.value = state.value.copy(queuedMessages = listOf(QueuedMessage("q", "qm", "Then open the PR.")))
        }
        compose.onNodeWithText("Waiting for server confirmation…").assertDoesNotExist()
        compose.onNode(hasSetTextAction()).assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
    }

    @Test fun anOlderIdenticalQueuedMessageMovingIntoTheTimelineDoesNotConfirmANewSend() {
        val older = QueuedMessage("q0", "qm0", "again")
        val state = mutableStateOf(runningThread.copy(queuedMessages = listOf(older)))
        compose.setContent { MaterialTheme { Conversation(state.value, {}, {}, { _, _, _ -> }, submitMessage = { _, _ -> }) } }
        compose.onNodeWithText("Queue a message…").performTextInput("again")
        compose.onNodeWithContentDescription("Queue message").performClick()
        compose.runOnIdle { state.value = state.value.copy(queuedMessages = emptyList(), messages = state.value.messages + ConversationMessage("qm0", "user", "again")) }
        compose.onNodeWithText("Waiting for server confirmation…").assertExists()
    }

    private fun submitAndCapture(outcomes: androidx.compose.runtime.MutableState<Map<String, SendOutcome>>, consumed: MutableList<String> = mutableListOf(), sent: Sent = Sent(), state: ClientState = runningThread, text: String = "later"): Sent {
        compose.setContent { MaterialTheme { Conversation(state, {}, {}, { _, _, _ -> }, submitMessage = { s, m -> sent.submissions += s to m },
            sendOutcomes = outcomes.value, onConsumeSendOutcome = { consumed += it }) } }
        compose.onNodeWithText("Queue a message…").performTextInput(text)
        compose.onNodeWithContentDescription("Queue message").performClick()
        return sent
    }

    @Test fun anAcceptedOutcomeForTheSubmissionClearsTheWaitAndIsConsumed() {
        val outcomes = mutableStateOf<Map<String, SendOutcome>>(emptyMap()); val consumed = mutableListOf<String>()
        val sent = submitAndCapture(outcomes, consumed)
        compose.onNodeWithText("Waiting for server confirmation…").assertExists()
        compose.runOnIdle { outcomes.value = mapOf(sent.submissions.single().first.id to SendOutcome.Accepted) }
        compose.onNodeWithText("Waiting for server confirmation…").assertDoesNotExist()
        compose.onNode(hasSetTextAction()).assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
        compose.runOnIdle { assertEquals(listOf(sent.submissions.single().first.id), consumed) }
    }

    @Test fun anotherSubmissionsOutcomeNeverSettlesThisOne() {
        val outcomes = mutableStateOf<Map<String, SendOutcome>>(emptyMap())
        submitAndCapture(outcomes)
        compose.runOnIdle { outcomes.value = mapOf("env:other:x" to SendOutcome.Accepted, "env:other:y" to SendOutcome.Failed) }
        compose.onNodeWithText("Waiting for server confirmation…").assertExists()
    }

    @Test fun aFailedOutcomeFreesTheComposerAndKeepsTheText() {
        val outcomes = mutableStateOf<Map<String, SendOutcome>>(emptyMap())
        val sent = submitAndCapture(outcomes)
        compose.runOnIdle { outcomes.value = mapOf(sent.submissions.single().first.id to SendOutcome.Failed) }
        compose.onNodeWithText("Waiting for server confirmation…").assertDoesNotExist()
        compose.onNodeWithText("later").assertExists()
    }

    @Test fun anOutcomeThatArrivedWhileTheComposerWasGoneSettlesItOnReturn() {
        val outcomes = mutableStateOf<Map<String, SendOutcome>>(emptyMap())
        val restoration = androidx.compose.ui.test.junit4.StateRestorationTester(compose)
        val sent = Sent()
        restoration.setContent { MaterialTheme { Conversation(runningThread, {}, {}, { _, _, _ -> }, submitMessage = { s, m -> sent.submissions += s to m }, sendOutcomes = outcomes.value) } }
        compose.onNodeWithText("Queue a message…").performTextInput("later")
        compose.onNodeWithContentDescription("Queue message").performClick()
        compose.onNodeWithText("Waiting for server confirmation…").assertExists()
        compose.runOnIdle { outcomes.value = mapOf(sent.submissions.single().first.id to SendOutcome.Failed) }
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Waiting for server confirmation…").assertDoesNotExist()
    }

    @Test fun typingAfterSubmitKeepsTheTextWhenTheSendIsAccepted() {
        val outcomes = mutableStateOf<Map<String, SendOutcome>>(emptyMap())
        val sent = submitAndCapture(outcomes)
        compose.onNode(hasSetTextAction()).performTextInput(" and more")
        compose.runOnIdle { outcomes.value = mapOf(sent.submissions.single().first.id to SendOutcome.Accepted) }
        compose.onNodeWithText("Waiting for server confirmation…").assertDoesNotExist()
        compose.onNode(hasSetTextAction()).assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("later and more")))
    }

    @Test fun anotherClientsIdenticalQueuedMessageDoesNotDiscardTheSubmissionSoALaterFailureRestoresTheText() {
        val outcomes = mutableStateOf<Map<String, SendOutcome>>(emptyMap())
        val state = mutableStateOf(runningThread)
        val sent = Sent()
        compose.setContent { MaterialTheme { Conversation(state.value, {}, {}, { _, _, _ -> }, submitMessage = { s, m -> sent.submissions += s to m }, sendOutcomes = outcomes.value) } }
        compose.onNodeWithText("Queue a message…").performTextInput("later")
        compose.onNodeWithContentDescription("Queue message").performClick()
        // Someone else queued the same text: the projection looks like a confirmation and frees the composer.
        compose.runOnIdle { state.value = state.value.copy(queuedMessages = listOf(QueuedMessage("other", "other-msg", "later"))) }
        compose.onNodeWithText("Waiting for server confirmation…").assertDoesNotExist()
        compose.onNode(hasSetTextAction()).assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
        // Our own send then fails: the text comes back.
        compose.runOnIdle { outcomes.value = mapOf(sent.submissions.single().first.id to SendOutcome.Failed) }
        compose.onNode(hasSetTextAction()).assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("later")))
    }

    @Test fun aFailureNeverOverwritesTextTheUserTypedAfterAPrematureConfirmation() {
        val outcomes = mutableStateOf<Map<String, SendOutcome>>(emptyMap())
        val state = mutableStateOf(runningThread)
        val sent = Sent()
        compose.setContent { MaterialTheme { Conversation(state.value, {}, {}, { _, _, _ -> }, submitMessage = { s, m -> sent.submissions += s to m }, sendOutcomes = outcomes.value) } }
        compose.onNodeWithText("Queue a message…").performTextInput("later")
        compose.onNodeWithContentDescription("Queue message").performClick()
        compose.runOnIdle { state.value = state.value.copy(queuedMessages = listOf(QueuedMessage("other", "other-msg", "later"))) }
        compose.onNode(hasSetTextAction()).performTextInput("something new")
        compose.runOnIdle { outcomes.value = mapOf(sent.submissions.single().first.id to SendOutcome.Failed) }
        compose.onNode(hasSetTextAction()).assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("something new")))
    }

    @Test fun heldQueueWithNoRowsStillOffersResume() {
        var resumed = 0
        val state = runningThread.copy(activeRunId = null, canStop = false, queueHeld = true, queuedMessages = emptyList())
        compose.setContent { MaterialTheme { Conversation(state, {}, {}, { _, _, _ -> }, onResumeQueue = { _, _ -> resumed++ }) } }
        compose.onNodeWithText("Queue paused").assertExists()
        compose.onNodeWithText("Resume").performClick()
        compose.runOnIdle { assertEquals(1, resumed) }
    }

    @Test fun noStripWhenNothingIsQueuedOrHeld() {
        compose.setContent { MaterialTheme { Conversation(runningThread, {}, {}, { _, _, _ -> }) } }
        compose.onNodeWithTag("queued-strip").assertDoesNotExist()
    }

    @Test fun queueControlsAreDisabledWhileAQueueOperationIsInFlight() {
        val state = runningThread.copy(activeRunId = null, canStop = false, queueHeld = true, queuedMessages = listOf(QueuedMessage("q1", "m1", "First", canSendNow = true)))
        val busy = mutableStateOf(emptySet<String>())
        compose.setContent { MaterialTheme { Conversation(state, {}, {}, { _, _, _ -> }, queueOperationKeys = busy.value) } }
        compose.onNodeWithText("Resume").assertIsEnabled()
        compose.runOnIdle { busy.value = setOf(stopKey("env", "fixture")) }
        compose.onNodeWithText("Resume").assertIsNotEnabled()
        compose.onNodeWithText("Send now").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Remove queued message").assertIsNotEnabled()
        compose.runOnIdle { busy.value = emptySet() }
        compose.onNodeWithText("Resume").assertIsEnabled()
    }

    @Test fun aLongQueueIsCappedAndScrollsSoTheComposerStaysOnScreen() {
        val rows = (1..8).map { QueuedMessage("q$it", "m$it", "Queued $it", canSendNow = true) }
        compose.setContent { MaterialTheme { Conversation(runningThread.copy(canSteer = true, queuedMessages = rows), {}, {}, { _, _, _ -> }) } }
        val density = compose.density
        val strip = compose.onNodeWithTag("queued-strip").fetchSemanticsNode().size.height
        assertTrue("strip $strip px stays within the cap plus chrome", strip <= with(density) { (QUEUE_STRIP_MAX_HEIGHT + 24.dp).roundToPx() })
        compose.onNodeWithText("Steer or queue a message…").assertIsDisplayed()
        compose.onNodeWithContentDescription("Stop").assertIsDisplayed()
    }


    @Test fun submissionCarriesTheEnvironmentAndThreadItWasMadeFor() {
        val outcomes = mutableStateOf<Map<String, SendOutcome>>(emptyMap())
        val sent = submitAndCapture(outcomes)
        val submission = sent.submissions.single().first
        assertEquals("env", submission.environmentId); assertEquals("fixture", submission.threadId)
        assertTrue(submission.id.startsWith("env:fixture:"))
    }

    @Test fun longPressOffersQueueAlongsideTheSteerDefault() {
        val sent = Sent()
        compose.setContent { MaterialTheme { Conversation(runningThread.copy(canSteer = true), {}, {}, { _, _, _ -> }, submitMessage = { s, m -> sent.submissions += s to m }) } }
        compose.onNodeWithText("Steer or queue a message…").performTextInput("later")
        compose.onNodeWithContentDescription("Steer message").performTouchInput { longClick() }
        compose.onNodeWithText("Redirect the running turn now").assertExists()
        compose.onNodeWithText("Queue message").performClick()
        compose.runOnIdle { assertEquals(listOf<FollowUpMode?>(FollowUpMode.Queue), sent.submissions.map { it.second }) }
    }

    @Test fun theMenuClosesWhenTheRunEnds() {
        val state = mutableStateOf(runningThread.copy(canSteer = true))
        compose.setContent { MaterialTheme { Conversation(state.value, {}, {}, { _, _, _ -> }, submitMessage = { _, _ -> }) } }
        compose.onNodeWithText("Steer or queue a message…").performTextInput("later")
        compose.onNodeWithContentDescription("Steer message").performTouchInput { longClick() }
        compose.onNodeWithText("Redirect the running turn now").assertExists()
        compose.runOnIdle { state.value = state.value.copy(activeRunId = null, canStop = false, canSteer = false) }
        compose.onNodeWithText("Redirect the running turn now").assertDoesNotExist()
        compose.onNodeWithContentDescription("Send message").assertExists()
    }

    @Test fun queuedStripRoutesSendNowAndRemoveAndResume() {
        val steered = mutableListOf<String>(); val cancelled = mutableListOf<String>(); var resumed = 0
        val state = runningThread.copy(activeRunId = null, canStop = false, queueHeld = true, queuedMessages = listOf(QueuedMessage("q1", "m1", "First", canSendNow = true), QueuedMessage("q2", "m2", "Second", canSendNow = true)))
        compose.setContent { MaterialTheme { Conversation(state, {}, {}, { _, _, _ -> }, onSteerQueued = { steered += it }, onCancelQueued = { cancelled += it }, onResumeQueue = { _, _ -> resumed++ }) } }
        compose.onNodeWithText("Queue paused").assertExists()
        compose.onNodeWithText("Resume").performClick()
        compose.onAllNodesWithText("Send now")[1].performClick()
        compose.onAllNodesWithContentDescription("Remove queued message")[0].performClick()
        compose.runOnIdle { assertEquals(1, resumed); assertEquals(listOf("q2"), steered); assertEquals(listOf("q1"), cancelled) }
    }

    @Test fun queuedStripReordersWithUpAndDownAndDisablesTheEnds() {
        val moves = mutableListOf<Pair<String, String?>>()
        val state = runningThread.copy(canSteer = true, queuedMessages = listOf(
            QueuedMessage("q1", "m1", "First", canSendNow = true), QueuedMessage("q2", "m2", "Second", canSendNow = true), QueuedMessage("q3", "m3", "Third", canSendNow = true)))
        compose.setContent { MaterialTheme { Conversation(state, {}, {}, { _, _, _ -> }, onReorderQueued = { id, before -> moves += id to before }) } }
        compose.onAllNodesWithContentDescription("Move queued message up")[0].assertIsNotEnabled()
        compose.onAllNodesWithContentDescription("Move queued message down")[2].assertIsNotEnabled()
        compose.onAllNodesWithContentDescription("Move queued message up")[2].performClick()
        compose.onAllNodesWithContentDescription("Move queued message down")[0].performClick()
        compose.onAllNodesWithContentDescription("Move queued message down")[1].performClick()
        compose.runOnIdle { assertEquals(listOf("q3" to "q2", "q1" to "q3", "q2" to null), moves) }
    }

    @Test fun aSingleQueuedMessageShowsNoMoveControls() {
        val state = runningThread.copy(canSteer = true, queuedMessages = listOf(QueuedMessage("q1", "m1", "First", canSendNow = true)))
        compose.setContent { MaterialTheme { Conversation(state, {}, {}, { _, _, _ -> }) } }
        compose.onNodeWithContentDescription("Move queued message up").assertDoesNotExist()
    }

    @Test fun sendNowFollowsEachRowsEligibilityNotTheRunsSteerability() {
        val state = runningThread.copy(canSteer = true, queuedMessages = listOf(
            QueuedMessage("q1", "m1", "First", canSendNow = false), QueuedMessage("q2", "m2", "Second", canSendNow = true)))
        compose.setContent { MaterialTheme { Conversation(state, {}, {}, { _, _, _ -> }) } }
        compose.onAllNodesWithText("Send now")[0].assertIsNotEnabled()
        compose.onAllNodesWithText("Send now")[1].assertIsEnabled()
        compose.onNodeWithText("Queue paused").assertDoesNotExist()
    }

    @Test fun anIneligibleRowStaysDisabledEvenWhenWritesAreOn() {
        val state = runningThread.copy(canSteer = true, queuedMessages = listOf(QueuedMessage("q1", "m1", "First")))
        compose.setContent { MaterialTheme { Conversation(state, {}, {}, { _, _, _ -> }) } }
        compose.onNodeWithText("Send now").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Remove queued message").assertIsEnabled()
    }

    @Test fun aSubmissionRestoredAfterProcessDeathIsSettledAsFailedAndKeepsItsText() {
        val restoration = androidx.compose.ui.test.junit4.StateRestorationTester(compose)
        val inFlight = mutableStateOf(emptySet<String>())
        val sent = Sent()
        restoration.setContent { MaterialTheme { Conversation(runningThread, {}, {}, { _, _, _ -> }, submitMessage = { s, m -> sent.submissions += s to m }, sendsInFlight = inFlight.value) } }
        compose.onNodeWithText("Queue a message…").performTextInput("later")
        compose.onNodeWithContentDescription("Queue message").performClick()
        compose.onNodeWithText("Waiting for server confirmation…").assertExists()
        // The fresh process knows neither an outcome nor an in-flight record for the restored id.
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Waiting for server confirmation…").assertDoesNotExist()
        compose.onNodeWithText("later").assertExists()
        compose.onNodeWithContentDescription("Queue message").assertIsEnabled()
    }

    @Test fun aRestoredSubmissionThatIsStillInFlightKeepsWaiting() {
        val restoration = androidx.compose.ui.test.junit4.StateRestorationTester(compose)
        val inFlight = mutableStateOf(emptySet<String>())
        val sent = Sent()
        restoration.setContent { MaterialTheme { Conversation(runningThread, {}, {}, { _, _, _ -> }, submitMessage = { s, m -> sent.submissions += s to m }, sendsInFlight = inFlight.value) } }
        compose.onNodeWithText("Queue a message…").performTextInput("later")
        compose.onNodeWithContentDescription("Queue message").performClick()
        compose.runOnIdle { inFlight.value = setOf(sent.submissions.single().first.id) }
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Waiting for server confirmation…").assertExists()
    }

    @Test fun queueActionsFollowTheRawWriteStateNotTheGracePeriod() {
        val live = runningThread.copy(activeRunId = null, canStop = false, canRead = true, canWriteThreads = true, queueHeld = true, queuedMessages = listOf(QueuedMessage("q1", "m1", "First", canSendNow = true)))
        val state = mutableStateOf(live)
        compose.mainClock.autoAdvance = false
        compose.setContent { MaterialTheme { Conversation(state.value, {}, {}, { _, _, _ -> }) } }
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText("Resume").assertIsEnabled()
        state.value = live.copy(canWrite = false, canRead = false); compose.mainClock.advanceTimeBy(300)
        compose.onNodeWithText("Resume").assertIsNotEnabled()
        compose.onNodeWithText("Send now").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Remove queued message").assertIsNotEnabled()
    }

    @Test fun stopIsDisabledWhileThisThreadsStopIsInFlight() {
        val state = mutableStateOf(runningThread)
        var stops = 0
        val pending = mutableStateOf(emptySet<String>())
        compose.setContent { MaterialTheme { Conversation(state.value, {}, { stops++ }, { _, _, _ -> }, stopPendingKeys = pending.value) } }
        compose.onNodeWithContentDescription("Stop").assertIsEnabled()
        compose.runOnIdle { pending.value = setOf(stopKey("env", "fixture")) }
        compose.onNodeWithContentDescription("Stop").assertIsNotEnabled()
        compose.runOnIdle { pending.value = setOf(stopKey("env", "other")) }
        compose.onNodeWithContentDescription("Stop").assertIsEnabled()
        compose.onNodeWithContentDescription("Stop").performClick()
        compose.runOnIdle { assertEquals(1, stops) }
    }

    /** Regression: a launched draft's composer kept its submission, so the project's next draft waited forever and refused to send. */
    @Test fun aSecondDraftInTheSameProjectStartsWithAFreshComposer() {
        val base = ClientState(connection = ConnectionStatus.Connected, canWrite = true, environment = SavedEnvironment("env", "Env", "https://e.test", "t"),
            projects = listOf(Project("p", "backend")), models = listOf(ModelOption("codex", "gpt-a", "Model A")))
        val first = ThreadDraft("p", base.models[0])
        val draft = mutableStateOf<ThreadDraft?>(first)
        val state = mutableStateOf(base)
        val sends = mutableListOf<String>()
        compose.setContent {
            val holder = rememberSaveableStateHolder()
            MaterialTheme {
                val d = draft.value
                holder.SaveableStateProvider("env:${if (d != null) draftComposerKey(d) else state.value.selectedThreadId}") {
                    Conversation(state.value, { sends += it }, {}, { _, _, _ -> }, draft = d)
                }
            }
        }
        compose.onNodeWithText("What should the agent do?").performTextInput("First task")
        compose.onNodeWithContentDescription("Send message").performClick()
        compose.onNodeWithText("Waiting for server confirmation…").assertExists()
        // The launch is accepted: the draft clears and its thread opens, so the draft composer never sees the message.
        compose.runOnIdle {
            draft.value = null
            state.value = base.copy(threads = listOf(ThreadSummary(first.threadId, "p", "First")), selectedThreadId = first.threadId,
                messages = listOf(ConversationMessage("m1", "user", "First task")))
        }
        compose.runOnIdle { draft.value = ThreadDraft("p", base.models[0]); state.value = base }
        compose.onNodeWithText("Waiting for server confirmation…").assertDoesNotExist()
        compose.onNode(hasSetTextAction()).assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
        compose.onNodeWithText("What should the agent do?").performTextInput("Second task")
        compose.onNodeWithContentDescription("Send message").performClick()
        compose.runOnIdle { assertEquals(listOf("First task", "Second task"), sends) }
    }

    @Test fun anUnreadableThreadShowsTheServersReasonAndRetries() {
        val reason = "Thread fixture has an unreadable event"
        val failed = ClientState(selectedThreadId = "fixture", canWriteThreads = true, connection = ConnectionStatus.Connected, threadError = reason)
        val state = mutableStateOf(failed)
        var retries = 0
        compose.setContent { MaterialTheme { Conversation(state.value, {}, {}, { _, _, _ -> }, onRetryThread = { retries++ }) } }
        compose.onNodeWithText("Couldn't load this conversation").assertIsDisplayed()
        compose.onNodeWithText("Nothing here yet").assertDoesNotExist()
        compose.onNodeWithText("Read only · reconnect to continue").assertDoesNotExist()
        compose.onNodeWithText(reason).assertIsDisplayed()
        compose.onNodeWithText("Retry").performClick()
        // Rows it already had stay below the reason.
        state.value = failed.copy(messages = listOf(ConversationMessage("m", "assistant", "Earlier answer")))
        compose.onNodeWithText("Earlier answer").assertIsDisplayed()
        compose.onNodeWithText(reason).assertIsDisplayed()
        compose.onNodeWithText("Retry").performClick()
        compose.runOnIdle { assertEquals(2, retries) }
    }
}
