package com.tajchert.trefoil.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.tajchert.trefoil.core.model.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Resume in the empty composer's button, `/fork` as a message and from the menu, and the reply's fork button. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ResumeForkUiTest {
    @get:Rule val compose = createComposeRule()

    private val base = ClientState(environment = SavedEnvironment("env", "Env", "https://e.test", "t"), connection = ConnectionStatus.Connected, selectedThreadId = "p", canWrite = true,
        threads = listOf(ThreadSummary("p", "proj", "Parent")), messages = listOf(ConversationMessage("u1", "user", "Hello"), ConversationMessage("a1", "assistant", "Done")))
    private val stopped = base.copy(runResume = RunResume("r1"))
    private val forkable = base.copy(forkPoint = ThreadForkPoint("p", "r1", "a1"))
    private val sent = mutableListOf<String>()
    private val opened = mutableListOf<String>()
    private var resumed = 0
    private var forks = 0
    private var consumed = 0
    private var state by mutableStateOf(base)
    private var forkState by mutableStateOf(ForkState())

    private fun show(initial: ClientState, draft: ThreadDraft? = null) {
        state = initial
        compose.setContent { MaterialTheme { Conversation(state, { sent += it }, {}, { _, _, _ -> }, draft = draft, submitMessage = { s, _ -> sent += s.text }, onOpenThread = { opened += it },
            onResumeQueue = { resumed++ }, fork = ForkUi(forkState, { forks++; forkState = ForkState(inFlight = true) }, { consumed++; forkState = forkState.copy(created = null) })) } }
    }
    private fun field() = compose.onNode(hasSetTextAction())
    private fun fieldText() = field().fetchSemanticsNode().config[SemanticsProperties.EditableText].text
    private fun button(label: String) = compose.onNodeWithContentDescription(label)
    private fun count(label: String, expected: Int) = compose.onAllNodesWithContentDescription(label).assertCountEquals(expected)

    @Test fun anEmptyComposerResumesAStoppedRunAndTypingSendsInstead() {
        show(stopped)
        button("Resume thread").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, resumed); assertTrue(sent.isEmpty()) }
        field().performTextInput("next")
        count("Resume thread", 0)
        button("Send message").performClick()
        compose.runOnIdle { assertEquals(listOf("next"), sent); assertEquals(1, resumed) }
    }

    @Test fun resumeIsDisabledOfflineAndAbsentWhileARequestWaitsOrNothingStopped() {
        show(stopped.copy(canWrite = false, connection = ConnectionStatus.Disconnected))
        button("Resume thread").assertIsNotEnabled()
        state = stopped.copy(runResume = RunResume("r1", blocked = true)); count("Resume thread", 0)
        state = base; count("Resume thread", 0)
        state = stopped.copy(canStop = true); count("Resume thread", 0); count("Stop", 1)
    }

    @Test fun aPausedQueueWaitsForThePendingRequestToo() {
        show(stopped.copy(queueHeld = true, runResume = RunResume("r1", blocked = true)))
        compose.onNodeWithText("Resume").assertIsNotEnabled()
        state = stopped.copy(queueHeld = true)
        compose.onNodeWithText("Resume").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, resumed) }
    }

    @Test fun aTypedForkForksOnceInsteadOfSendingAndOpensTheNewThread() {
        show(forkable)
        field().performTextInput("/fork")
        button("Send message").performClick()
        compose.runOnIdle { assertEquals(1, forks); assertTrue(sent.isEmpty()) }
        assertEquals("", fieldText())
        button("Fork from this response").assertIsNotEnabled()
        forkState = ForkState(created = ForkCreated("env", "p", "new"))
        compose.runOnIdle { assertEquals(listOf("new"), opened); assertEquals(1, consumed) }
    }

    @Test fun aForkThatIsNotPossibleSaysSoAndKeepsTheText() {
        show(base)
        field().performTextInput("/fork")
        button("Send message").performClick()
        compose.onNodeWithText(FORK_UNAVAILABLE).assertExists()
        compose.runOnIdle { assertEquals(0, forks); assertTrue(sent.isEmpty()) }
        assertEquals("/fork", fieldText())
    }

    @Test fun choosingForkInTheMenuForksAtOnce() {
        show(forkable)
        field().performTextInput("/fo")
        compose.onNodeWithTag("composer-command:cmd:fork").performClick()
        compose.runOnIdle { assertEquals(1, forks) }
        assertEquals("", fieldText())
    }

    @Test fun theForkButtonIsOnTheForkableReplyAndNeedsWriteAccess() {
        show(forkable)
        button("Fork from this response").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, forks) }
        forkState = ForkState()
        state = forkable.copy(canWrite = false, connection = ConnectionStatus.Disconnected)
        button("Fork from this response").assertIsNotEnabled()
        state = base; count("Fork from this response", 0)
    }

    @Test fun aForkFinishedElsewhereIsConsumedWithoutOpening() {
        show(forkable)
        button("Fork from this response").performClick()
        state = forkable.copy(selectedThreadId = "other", threads = forkable.threads + ThreadSummary("other", "proj", "Other"))
        compose.waitForIdle()
        forkState = ForkState(created = ForkCreated("env", "p", "new"))
        compose.runOnIdle { assertTrue(opened.isEmpty()); assertEquals(1, consumed) }
    }

    @Test fun inANewThreadForkIsAnOrdinaryPrompt() {
        show(base.copy(selectedThreadId = null, messages = emptyList(), models = listOf(ModelOption("codex", "gpt"))), draft = ThreadDraft("proj", ModelOption("codex", "gpt")))
        field().performTextInput("/fork")
        button("Send message").performClick()
        compose.runOnIdle { assertEquals(0, forks); assertEquals(listOf("/fork"), sent) }
    }
}
