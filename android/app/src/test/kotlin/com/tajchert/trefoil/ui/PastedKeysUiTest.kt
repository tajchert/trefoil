package com.tajchert.trefoil.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.setValue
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
class PastedKeysUiTest {
    @get:Rule val compose = createComposeRule()

    private val key = "ghp_" + "aB3dEF5gH7jK9mN1pQ2rS4tU6vW8xY0zA".repeat(2).take(36)
    private val file = "/srv/t3/secrets/files/" + "0123456789abcdef".repeat(2)
    private val secret = SecretRequest("s", "t", SecretRequestStatus.Pending, "Example API key")

    private var offers by mutableStateOf(emptyMap<String, PastedKeyOffer>())
    private var canStore by mutableStateOf(true)
    private var saves = 0
    /** Every text the composer handed to its owner, which is what a draft stores. */
    private val drafts = mutableListOf<String>()
    private var text by mutableStateOf("")
    private val sent = mutableListOf<String>()

    private fun ui() = PastedKeysUi(canStore, if (canStore) null else "Reconnect to save privately.", offers,
        onOffer = { thread, offer -> offers = offers + (thread to offer) }, onSave = { saves++ },
        onTake = { thread, offer -> (offers[thread] === offer).also { if (it) offers = offers - thread } })
    private fun state(vararg activities: ToolActivity) = ClientState(selectedThreadId = "t", canWrite = true, canWriteThreads = true, connection = ConnectionStatus.Connected,
        activities = activities.toList(), threads = listOf(ThreadSummary("t", "p", "T")))
    private fun composer(start: String = "", state: ClientState = state(), secrets: SecretDrafts = SecretDrafts(), cards: RequestCardsUi = RequestCardsUi(canAnswer = true)) {
        text = start
        compose.setContent {
            CompositionLocalProvider(LocalPastedKeys provides ui(), LocalRequestCards provides cards, LocalSecretDrafts provides secrets) {
                MaterialTheme {
                    ConversationComposer(state, null, text, { drafts += it; text = it }, waiting = false, stopPending = false, onSetRuntimeMode = {}, onSetModel = {},
                        onSetModelOption = { _, _ -> }, stop = {}, onSend = { sent += text }, onCancelQueued = {}, onSteerQueued = {}, onResumeQueue = { _, _ -> })
                }
            }
        }
    }
    private fun field() = compose.onNode(hasSetTextAction())
    private fun move(change: (PastedKeyOffer) -> PastedKeyOffer) = compose.runOnIdle { offers = offers + ("t" to change(offers.getValue("t"))) }

    @Test fun aPastedKeyWaitsOutsideTheDraftUntilItIsSaved() {
        composer("Use  now")
        field().performTextReplacement("Use $key now")
        compose.onNodeWithText("Save this key privately?").assertExists()
        compose.onNodeWithText("GITHUB_TOKEN looks like an API key.", substring = true).assertExists()
        compose.onAllNodesWithText(key, substring = true).assertCountEquals(0)
        compose.onNodeWithContentDescription("Send message").assertIsNotEnabled()
        compose.onNodeWithText("Save privately").performClick()
        compose.runOnIdle { assertEquals(1, saves); assertEquals("Use  now", text) }
        move { it.with(status = PastedKeyStatus.Saving) }
        compose.onNodeWithText("Saving…").assertExists()
        compose.onAllNodesWithText("Paste as text").assertCountEquals(0)
        move { it.with(listOf(file), PastedKeyStatus.Saved) }
        compose.runOnIdle {
            assertEquals("Use ${pastedSecretReference("GITHUB_TOKEN", file)}  now", text)
            assertTrue(offers.isEmpty())
            assertTrue("The key never reached the draft", drafts.none { key in it })
        }
        compose.onAllNodesWithTag("pasted-key-card").assertCountEquals(0)
    }

    @Test fun theUserCanKeepTheTextAsPasted() {
        composer("Use ")
        field().performTextReplacement("Use $key")
        compose.runOnIdle { assertTrue(drafts.none { key in it }) }
        compose.onNodeWithText("Paste as text").performClick()
        compose.runOnIdle { assertEquals("Use $key", text); assertTrue(offers.isEmpty()); assertEquals(0, saves) }
        // Editing on does not ask about the same key again.
        field().performTextInput("!")
        compose.runOnIdle { assertTrue(offers.isEmpty()) }
    }

    @Test fun aFailureAnUnknownOutcomeAndADisconnectKeepBothTheWordsAndTheWayOut() {
        composer("Words ")
        field().performTextReplacement("Words $key")
        move { it.with(status = PastedKeyStatus.Failed("Could not store the secret.")) }
        compose.onNodeWithText("Could not store the secret.").assertExists()
        move { it.with(status = PastedKeyStatus.Unknown) }
        compose.onNodeWithText("T3 may not have saved the key.", substring = true).assertExists()
        compose.runOnIdle { canStore = false }
        compose.onNodeWithText("Reconnect to save privately.").assertExists()
        compose.onNodeWithText("Save privately").assertIsNotEnabled()
        compose.runOnIdle { assertEquals("Words ", text) }
        compose.onNodeWithText("Paste as text").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals("Words $key", text) }
    }

    @Test fun withoutSupportOrAConnectionAPasteStaysText() {
        canStore = false
        composer()
        field().performTextReplacement(key)
        compose.runOnIdle { assertEquals(key, text); assertTrue(offers.isEmpty()) }
    }

    @Test fun aLoneKeyFillsThePendingRequestInstead() {
        val secrets = SecretDrafts()
        composer("Words", state(ToolActivity("s", "Secret", kind = "secret_request", status = "running", secretRequest = secret)), secrets)
        field().performTextReplacement("Words $key")
        compose.runOnIdle {
            assertEquals(key, secrets["s", ""])
            assertEquals("Words", text)
            assertTrue(offers.isEmpty() && drafts.isEmpty())
        }
    }

    @Test fun onlyAnOpenRequestWithAnEmptySecretFieldIsFilled() {
        fun row(request: SecretRequest) = ToolActivity(request.itemId, "Secret", kind = "secret_request", status = "running", secretRequest = request)
        val ready = RequestCardsUi(canAnswer = true)
        fun fill(request: SecretRequest, ui: RequestCardsUi = ready, drafts: SecretDrafts = SecretDrafts()) = fillPendingSecretRequest(listOf(row(request)), ui, drafts, key)
        assertTrue(fill(secret))
        assertFalse(fill(secret, RequestCardsUi()))
        assertFalse(fill(secret.copy(status = SecretRequestStatus.Saved)))
        assertFalse(fill(secret.copy(inherited = true)))
        assertFalse(fill(secret, drafts = SecretDrafts().apply { this["s", ""] = "typed" }))
        assertFalse(fill(secret, RequestCardsUi(canAnswer = true, answers = mapOf(requestCardKey("t", "s") to RequestAnswerState.Sending(RequestAnswer.Accept)))))
        val drafts = SecretDrafts()
        assertTrue(fill(secret.copy(fields = listOf(SecretRequestField("user", "Email", secret = false), SecretRequestField("password", "Password"))), drafts = drafts))
        assertEquals("" to key, drafts["s", "user"] to drafts["s", "password"])
        val newest = SecretDrafts()
        assertTrue(fillPendingSecretRequest(listOf(row(secret), row(secret.copy(itemId = "s2"))), ready, newest, key))
        assertEquals("" to key, newest["s", ""] to newest["s2", ""])
    }

    @Test fun theWholeConversationNeverSavesOrSendsAWaitingKey() {
        val registry = SaveableStateRegistry(emptyMap()) { true }
        compose.setContent { CompositionLocalProvider(LocalSaveableStateRegistry provides registry, LocalPastedKeys provides ui()) {
            MaterialTheme { Conversation(state(), { sent += it }, {}, { _, _, _ -> }) } } }
        field().performTextInput("Words ")
        field().performTextInput(key)
        compose.onNodeWithTag("pasted-key-card").assertExists()
        compose.onNodeWithContentDescription("Send message").assertIsNotEnabled()
        compose.runOnIdle {
            assertFalse(registry.performSave().toString().contains(key))
            assertTrue(sent.isEmpty())
        }
    }

    @Test fun aSentReferenceShowsOnlyItsName() {
        compose.setContent { MaterialTheme { UserWords("Use ${pastedSecretReference("GITHUB_TOKEN", file)} now") } }
        compose.onAllNodesWithText("GITHUB_TOKEN", substring = true).onFirst().assertExists()
        compose.onAllNodesWithText("secrets/files", substring = true).assertCountEquals(0)
    }
}
