package com.tajchert.trefoil.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.tajchert.trefoil.core.model.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h1200dp")
class RequestCardsUiTest {
    @get:Rule val compose = createComposeRule()

    private val value = "fake-secret-value"
    private val single = SecretRequest("s", "t", SecretRequestStatus.Pending, "Example API key", "To deploy")
    private val multi = single.copy(label = "Example login", toFile = true, fields = listOf(
        SecretRequestField("user", "Email", secret = false), SecretRequestField("password", "Password"), SecretRequestField("otp", "Code", optional = true)))
    private val report = FeedbackRequest("f", "t", FeedbackRequestStatus.Pending,
        FeedbackPreview("bug", "Terminal tool", "It works", "It fails", "", FeedbackTrace(1, false, listOf(FeedbackTraceEntry(1, "user", length = 5)))),
        FeedbackTrace(1, false, listOf(FeedbackTraceEntry(1, "user", length = 5, text = "Hello"))))

    private val answers = mutableListOf<SecretRequestAnswer>()
    private val reports = mutableListOf<Pair<Boolean, Boolean>>()
    private fun ui(answer: RequestAnswerState? = null, canAnswer: Boolean = true, blocked: String? = null, itemId: String = "s") = RequestCardsUi(canAnswer, blocked,
        answer?.let { mapOf(requestCardKey("t", itemId) to it) }.orEmpty(), { _, a -> answers += a }, { _, send, include -> reports += send to include })
    private fun field(key: String) = compose.onNodeWithTag("secret-field:s:$key")
    private fun shownText(key: String) = field(key).fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    private fun state(vararg activities: ToolActivity) = ClientState(selectedThreadId = "t", canWrite = true, canWriteThreads = true, connection = ConnectionStatus.Connected,
        messages = listOf(ConversationMessage("m", "user", "Hello")), activities = activities.toList(), threads = listOf(ThreadSummary("t", "p", "T")))
    private fun secretRow(request: SecretRequest = single) = ToolActivity(request.itemId, "Secret", kind = "secret_request", status = "running", secretRequest = request)

    @Test fun aSecretIsMaskedUntilShownAndLeavesTheFieldOnSave() {
        val drafts = SecretDrafts()
        compose.setContent { MaterialTheme { SecretRequestCard(single, ui(), drafts) } }
        compose.onNodeWithText("Save securely").assertIsNotEnabled()
        field("").performTextInput(" $value ")
        assertFalse("Masked", shownText("").contains(value))
        field("").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        compose.onNodeWithContentDescription("Show Example API key").performClick()
        assertTrue(shownText("").contains(value))
        compose.onNodeWithContentDescription("Hide Example API key").performClick()
        assertFalse(shownText("").contains(value))
        compose.onNodeWithText("Save securely").performClick()
        compose.runOnIdle {
            assertEquals(value, (answers.single() as SecretRequestAnswer.SaveValue).secret)
            assertEquals("", drafts["s", ""])
        }
    }

    @Test fun decliningSendsNoValueAndDropsIt() {
        val drafts = SecretDrafts().apply { this["s", ""] = value }
        compose.setContent { MaterialTheme { SecretRequestCard(single, ui(), drafts) } }
        compose.onNodeWithText("Decline").performClick()
        compose.runOnIdle { assertEquals(listOf<SecretRequestAnswer>(SecretRequestAnswer.Decline), answers); assertEquals("", drafts["s", ""]) }
    }

    @Test fun fieldsShowPlainOnesAndNeedOnlyRequiredOnes() {
        val drafts = SecretDrafts()
        compose.setContent { MaterialTheme { SecretRequestCard(multi, ui(), drafts) } }
        compose.onNodeWithText("Code (optional)").assertExists()
        field("user").performTextInput("me@example.com")
        assertEquals("me@example.com", shownText("user"))
        compose.onAllNodesWithContentDescription("Show Email").assertCountEquals(0)
        compose.onNodeWithText("Save securely").assertIsNotEnabled()
        field("password").performTextInput(value)
        compose.onNodeWithText("Save securely").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(mapOf("user" to "me@example.com", "password" to value), (answers.single() as SecretRequestAnswer.SaveFields).values) }
    }

    @Test fun offlineTakesNoInputAndSaysWhy() {
        compose.setContent { MaterialTheme { SecretRequestCard(single, ui(canAnswer = false, blocked = "Reconnect to answer."), SecretDrafts()) } }
        compose.onNodeWithText("Reconnect to answer.").assertExists()
        compose.onNodeWithText("Example API key").assertExists()
        compose.onAllNodesWithTag("secret-field:s:").assertCountEquals(0)
        compose.onAllNodesWithText("Save securely").assertCountEquals(0)
        compose.onAllNodesWithText("Decline").assertCountEquals(0)
    }

    @Test fun outcomesShowOnTheCard() {
        var answer by mutableStateOf<RequestAnswerState?>(RequestAnswerState.Sending(RequestAnswer.Accept))
        compose.setContent { MaterialTheme { SecretRequestCard(single, ui(answer), SecretDrafts()) } }
        compose.onNodeWithText("Saving…").assertExists()
        compose.onAllNodesWithText("Save securely").assertCountEquals(0)
        answer = RequestAnswerState.Failed("Could not store the secret.")
        compose.onNodeWithText("Could not store the secret.").assertExists()
        compose.onNodeWithText("Save securely").assertExists()
        answer = RequestAnswerState.Unknown
        compose.onNodeWithText("Your answer may not have reached T3.", substring = true).assertExists()
        answer = RequestAnswerState.Accepted(RequestAnswer.Accept)
        compose.onNodeWithText("Example API key · Saved securely and kept private").assertExists()
        assertTrue(answers.isEmpty())
    }

    @Test fun anAnswerFromAnotherClientDropsWhatWasTyped() {
        val drafts = SecretDrafts().apply { this["s", ""] = value }
        var request by mutableStateOf(single)
        compose.setContent { MaterialTheme { SecretRequestCard(request, ui(RequestAnswerState.Unknown), drafts) } }
        request = single.copy(status = SecretRequestStatus.Saved)
        compose.onNodeWithText("Example API key · Saved securely and kept private").assertExists()
        compose.onAllNodesWithText("may not have reached", substring = true).assertCountEquals(0)
        compose.runOnIdle { assertEquals("", drafts["s", ""]) }
    }

    @Test fun thePageButtonOpensOnlyWebAddresses() {
        val opened = mutableListOf<String>()
        var request by mutableStateOf(single.copy(url = "https://example.com/keys"))
        compose.setContent { CompositionLocalProvider(LocalUriHandler provides object : UriHandler { override fun openUri(uri: String) { opened += uri } }) {
            MaterialTheme { SecretRequestCard(request, ui(), SecretDrafts()) } } }
        compose.onNodeWithText("Open example.com").performClick()
        compose.runOnIdle { assertEquals(listOf("https://example.com/keys"), opened) }
        request = single.copy(url = "javascript:alert(1)")
        compose.onAllNodesWithText("Open", substring = true).assertCountEquals(0)
    }

    @Test fun aReportShowsItsTextBeforeSending() {
        compose.setContent { MaterialTheme { FeedbackRequestCard(report, ui()) } }
        for (text in listOf("Bug", "Terminal tool", "It works", "It fails")) compose.onNodeWithText(text).assertExists()
        compose.onNodeWithText("Outline of 1 recent turn, no message text · Show").performClick()
        compose.onNodeWithText("Turn 1 · You · 5 characters").assertExists()
        compose.onAllNodesWithText("Hello").assertCountEquals(0)
        compose.onNodeWithText("Include the conversation").performClick()
        compose.onNodeWithText("Hello").assertExists()
        compose.onNodeWithText("Send").performClick()
        compose.runOnIdle { assertEquals(listOf(true to true), reports) }
    }

    @Test fun aReportCanBeDeclinedEvenWhenItCannotBeShownInFull() {
        compose.setContent { MaterialTheme { FeedbackRequestCard(report.copy(complete = false), ui()) } }
        compose.onNodeWithText("Send").assertIsNotEnabled()
        compose.onNodeWithText("cannot be sent from here", substring = true).assertExists()
        compose.onNodeWithText("Don't send").performClick()
        compose.runOnIdle { assertEquals(listOf(false to false), reports) }
    }

    @Test fun reportOutcomesShowOnTheCard() {
        var answer by mutableStateOf<RequestAnswerState?>(RequestAnswerState.Sending(RequestAnswer.Accept))
        compose.setContent { MaterialTheme { FeedbackRequestCard(report, ui(answer, itemId = "f")) } }
        compose.onNodeWithText("Sending…").assertExists()
        compose.onAllNodesWithText("Send").assertCountEquals(0)
        answer = RequestAnswerState.Unknown
        compose.onNodeWithText("If this report is still open", substring = true).assertExists()
        answer = RequestAnswerState.Accepted(RequestAnswer.Accept)
        compose.onNodeWithText("Feedback for the T3 team · Sent").performClick()
        compose.onNodeWithText("Terminal tool").assertExists()
    }

    @Test fun theConversationKeepsTypedValuesOutOfSavedStateAndDropsThemOnLeaving() {
        val registry = SaveableStateRegistry(null) { true }
        var thread by mutableStateOf("t")
        compose.setContent { CompositionLocalProvider(LocalSaveableStateRegistry provides registry, LocalRequestCards provides ui()) {
            MaterialTheme { Conversation(state(secretRow()).copy(selectedThreadId = thread), {}, {}, { _, _, _ -> }) } } }
        field("").performTextInput(value)
        compose.onNodeWithContentDescription("Show Example API key").performClick()
        assertTrue(shownText("").contains(value))
        compose.runOnIdle { assertFalse(registry.performSave().toString().contains(value)) }
        thread = "other"; compose.waitForIdle()
        thread = "t"; compose.waitForIdle()
        assertFalse(shownText("").contains(value))
    }

    @Test fun theInspectorShowsRequestsReadOnly() {
        compose.setContent { CompositionLocalProvider(LocalRequestCards provides ui()) {
            MaterialTheme { Conversation(state(secretRow()), {}, {}, { _, _, _ -> }, readOnlyNotice = "Read-only") } } }
        compose.onNodeWithText("Open the thread full screen to answer.").assertExists()
        compose.onAllNodesWithText("Decline").assertCountEquals(0)
    }

    @Test fun requestsStandAloneAndDoNotKeepAFinishedTurnOpen() {
        val work = ToolActivity("a", "Read", status = "completed", kind = "command_execution", runId = "r", ordinal = 1)
        val asked = secretRow().copy(runId = "r", ordinal = 2)
        val sent = ToolActivity("f", "Report", status = "running", kind = "feedback_request", runId = "r", ordinal = 3, feedbackRequest = report)
        assertEquals(3, conversationTimeline(emptyList(), listOf(work, asked, sent)).size)
        assertTrue(asked.standalone && sent.standalone && asked.isRequestCard && sent.isRequestCard)
        assertFalse(work.isRequestCard)
    }

    @Test fun draftsNeverPrintTheirValues() = assertFalse(SecretDrafts().apply { this["s", ""] = value }.toString().contains(value))
}
