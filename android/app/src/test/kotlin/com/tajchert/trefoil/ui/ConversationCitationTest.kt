package com.tajchert.trefoil.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import com.tajchert.trefoil.core.model.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class ConversationCitationTest {
    @get:Rule val compose = createComposeRule()

    private val goTo = SemanticsMatcher("onClickLabel == Go to message") { it.config.getOrNull(SemanticsActions.OnClick)?.label == "Go to message" }

    private fun show(environmentId: String, messageId: String) {
        // A fork keeps the source thread's id in the quotes it inherited.
        val quote = serializeAssistantCitation(AssistantCitation(environmentId, "source", messageId, "quoted words", 0, 12, "", ""))
        val state = ClientState(
            environment = SavedEnvironment("env", "Mac", "https://example.test", "token"), connection = ConnectionStatus.Connected, canWrite = true,
            projects = listOf(Project("p", "app")), threads = listOf(ThreadSummary("fork", "p", "Fork")), selectedThreadId = "fork",
            messages = listOf(ConversationMessage("a1", "assistant", "The reply with quoted words", ordinal = 0), ConversationMessage("u1", "user", "$quote\n\nWhy?", ordinal = 1)),
        )
        compose.setContent { TrefoilTheme { Box(Modifier.size(390.dp, 844.dp)) { Conversation(state, send = {}, interrupt = {}, respond = { _, _, _ -> }) } } }
        compose.waitForIdle()
    }

    @Test fun aQuoteInheritedByAForkOpensOnTheReplyInTheFork() {
        show("env", "a1")
        compose.onAllNodes(goTo).assertCountEquals(1)
    }

    @Test fun aQuoteFromAnotherMachineDoesNotOpen() {
        show("elsewhere", "a1")
        compose.onAllNodes(goTo).assertCountEquals(0)
    }

    @Test fun aQuoteWhoseReplyIsNotHereDoesNotOpen() {
        show("env", "gone")
        compose.onAllNodes(goTo).assertCountEquals(0)
    }
}
