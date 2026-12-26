package com.tajchert.trefoil.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextRange
import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.session.ComposerDraft
import com.tajchert.trefoil.core.session.ComposerDraftKey
import com.tajchert.trefoil.voice.CredentialCheck
import com.tajchert.trefoil.voice.DictationController
import com.tajchert.trefoil.voice.DictationState
import com.tajchert.trefoil.voice.Transcript
import com.tajchert.trefoil.voice.VoiceSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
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

    private var offer by mutableStateOf<PastedKeyOffer?>(null)
    private var canStore by mutableStateOf(true)
    private var saves = 0
    /** Every text the composer handed to its owner, which is what a draft stores. */
    private val drafts = mutableListOf<String>()
    private var text by mutableStateOf("")
    private val sent = mutableListOf<String>()

    private fun ui(target: ThreadTarget? = null) = PastedKeysUi(canStore, if (canStore) null else "Reconnect to save privately.", offer, target,
        onOffer = { offer = it }, onSave = { saves++ }, onTake = { taken -> (offer === taken).also { if (it) offer = null } })
    private fun state(vararg activities: ToolActivity) = ClientState(selectedThreadId = "t", canWrite = true, canWriteThreads = true, connection = ConnectionStatus.Connected,
        activities = activities.toList(), threads = listOf(ThreadSummary("t", "p", "T")))
    private fun composer(start: String = "", state: ClientState = state()) {
        text = start
        compose.setContent {
            CompositionLocalProvider(LocalPastedKeys provides ui()) {
                MaterialTheme {
                    ConversationComposer(state, null, text, { drafts += it; text = it }, waiting = false, stopPending = false, onSetRuntimeMode = {}, onSetModel = {},
                        onSetModelOption = { _, _ -> }, stop = {}, onSend = { sent += text }, onCancelQueued = {}, onSteerQueued = {}, onResumeQueue = { _, _ -> })
                }
            }
        }
    }
    private fun conversation(state: ClientState, voice: VoiceDictationUi? = null, stored: MutableMap<ComposerDraftKey, String>? = null) = compose.setContent {
        CompositionLocalProvider(LocalPastedKeys provides ui(), LocalRequestCards provides RequestCardsUi(canAnswer = true), LocalVoiceDictation provides voice) {
            MaterialTheme { Conversation(state, { sent += it }, {}, { _, _, _ -> }, composerDrafts = if (stored == null) ComposerDraftUi() else ComposerDraftUi(get = { key -> stored[key]?.let { ComposerDraft(key, it, updatedAtMillis = 0) } }, updateText = { key, value -> stored[key] = value }, loaded = true)) }
        }
    }
    /** The composer's field next to cards that have fields of their own. */
    private fun message() = compose.onNode(hasSetTextAction() and !SemanticsMatcher("is a card's field") { node -> node.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("secret-field:") == true })
    private fun field() = compose.onNode(hasSetTextAction())
    private fun move(change: (PastedKeyOffer) -> PastedKeyOffer) = compose.runOnIdle { offer = change(offer!!) }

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
            assertTrue(offer == null)
            assertTrue("The key never reached the draft", drafts.none { key in it })
        }
        compose.onAllNodesWithTag("pasted-key-card").assertCountEquals(0)
    }

    @Test fun theUserCanKeepTheTextAsPasted() {
        composer("Use ")
        field().performTextReplacement("Use $key")
        compose.runOnIdle { assertTrue(drafts.none { key in it }) }
        compose.onNodeWithText("Paste as text").performClick()
        compose.runOnIdle { assertEquals("Use $key", text); assertTrue(offer == null); assertEquals(0, saves) }
        // Editing on does not ask about the same key again.
        field().performTextInput("!")
        compose.runOnIdle { assertTrue(offer == null) }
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
        compose.runOnIdle { assertEquals(key, text); assertTrue(offer == null) }
    }

    private fun row(request: SecretRequest, ordinal: Int? = null) = ToolActivity(request.itemId, "Secret", kind = "secret_request", status = "running", ordinal = ordinal, secretRequest = request)

    @Test fun removingDropsTheKeyAndLeavesTheWords() {
        composer("Words ")
        field().performTextReplacement("Words $key")
        move { it.with(status = PastedKeyStatus.Saving) }
        compose.onAllNodesWithText("Remove").assertCountEquals(0)
        move { it.with(status = PastedKeyStatus.Unknown) }
        compose.runOnIdle { canStore = false }
        compose.onNodeWithText("Remove").assertIsEnabled().performClick()
        compose.runOnIdle {
            assertNull(offer)
            assertEquals("Words ", text)
            assertEquals("An unknown save is not repeated", 0, saves)
            assertTrue(drafts.none { key in it })
        }
    }

    @Test fun openingAnOfferCountsAsAnEditEvenWhenTheWordsStay() {
        composer("Words ")
        field().performTextReplacement("Words $key")
        compose.runOnIdle { assertEquals(listOf("Words "), drafts) }
    }

    @Test fun theCommandMenuWaitsForTheChoice() {
        composer("/")
        field().performTextInputSelection(TextRange(1))
        compose.onNodeWithTag("composer-command-menu").assertExists()
        compose.runOnIdle { offer = PastedKeyOffer("/", "", key, listOf(PastedSecret(key, "KEY", key))) }
        compose.onAllNodesWithTag("composer-command-menu").assertCountEquals(0)
    }

    @Test fun onlyTheConversationAKeyWasPastedInShowsItAndAStaleOneCannotSave() {
        offer = PastedKeyOffer("", "", key, listOf(PastedSecret(key, "KEY", key)))
        val mine = ui(ThreadTarget("e", "t"))
        assertSame(mine, mine.forConversation("e", "t", fresh = true))
        for (other in listOf(mine.forConversation("e", "u", true), mine.forConversation("other", "t", true), mine.forConversation("e", null, false))) {
            assertNull(other.offer); assertFalse(other.canStore)
        }
        val stale = mine.forConversation("e", "t", fresh = false)
        assertFalse(stale.canStore)
        assertEquals("Catching up with this thread…", stale.blockedReason)
        assertTrue("Still there to remove", stale.onTake(stale.offer!!))
        canStore = false
        assertEquals("The first reason wins", "Reconnect to save privately.", ui(ThreadTarget("e", "t")).forConversation("e", "t", fresh = false).blockedReason)
    }

    @Test fun aLoneKeyFillsThePendingRequestInstead() {
        conversation(state(row(secret)))
        message().performTextInput("Words")
        message().performTextInput("\n")
        message().performTextInput(key)
        compose.onNodeWithTag("secret-field:s:").assert(hasTextLength(key.length))
        compose.runOnIdle { assertNull(offer) }
        compose.onAllNodesWithTag("pasted-key-card").assertCountEquals(0)
    }

    @Test fun aCardOffScreenScrollsIntoViewWhenItIsFilled() {
        val messages = List(30) { ConversationMessage("m$it", "assistant", "Line $it\n\nmore\n\nmore", ordinal = it + 2) }
        conversation(state(row(secret, ordinal = 1)).copy(messages = messages))
        // Its pending card sits at the end; a reader who scrolled up no longer sees it.
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        compose.onAllNodesWithTag("secret-request:s").assertCountEquals(0)
        message().performTextInput(key)
        compose.waitForIdle()
        compose.onNodeWithTag("secret-field:s:").assertIsDisplayed().assert(hasTextLength(key.length))
        compose.runOnIdle { assertNull(offer) }
    }

    @Test fun aPendingCardOlderThanTheTurnWindowIsStillShownAndFilled() {
        val messages = List(60) { ConversationMessage("m$it", if (it % 2 == 0) "user" else "assistant", "Words $it", ordinal = it + 2) }
        conversation(state(row(secret, ordinal = 1)).copy(messages = messages))
        message().performTextInput(key)
        compose.onNodeWithTag("secret-field:s:").assert(hasTextLength(key.length))
        compose.runOnIdle { assertNull(offer) }
    }

    @Test fun aLateTranscriptIsKeptWhileAKeyWaits() {
        val stored = mutableStateMapOf<ComposerDraftKey, String>()
        val router = DictationRouter({ stored[it] }, { k, v -> stored[k] = v })
        val controller = IdleDictation()
        val target = ComposerDraftKey.Reply("e", "t")
        conversation(state().copy(environment = SavedEnvironment("e", "Here", "https://here.example", "unused")), voice = VoiceDictationUi(controller, { it() }, {}, router), stored = stored)
        message().performTextInput("Words ")
        message().performTextInput(key)
        compose.onNodeWithContentDescription("Start dictation").assertIsNotEnabled()
        compose.runOnIdle { assertTrue(router.route(Transcript(target.dictationTarget(), "spoken"))) }
        compose.onNodeWithText("Words spoken").assertExists()
        compose.runOnIdle { assertEquals("Words spoken", stored[target]) }
        compose.onNodeWithText("Remove").performClick()
        compose.onNodeWithText("Words spoken").assertExists()
        compose.onNodeWithContentDescription("Start dictation").assertIsEnabled()
    }

    private class IdleDictation : DictationController {
        override val state: StateFlow<DictationState> = MutableStateFlow(DictationState.Idle)
        override val settings: StateFlow<VoiceSettings> = MutableStateFlow(VoiceSettings())
        override val transcripts: Flow<Transcript> = emptyFlow()
        override fun start(target: String, prompt: String?) = Unit
        override fun stop() = Unit
        override fun cancel() = Unit
        override fun retry() = Unit
        override fun dismiss() = Unit
        override suspend fun saveSettings(accountId: String, token: String?, language: DictationLanguage, useThreadHints: Boolean) = Unit
        override suspend fun verifyCredentials(): CredentialCheck = CredentialCheck.Ok
    }

    private fun hasTextLength(length: Int) = SemanticsMatcher("has $length characters") { it.config.getOrNull(SemanticsProperties.EditableText)?.length == length }

    @Test fun onlyAnOpenRequestOfThisThreadWithAnEmptySecretFieldIsFilled() {
        fun entry(request: SecretRequest) = ConversationEntry.Activities(listOf(row(request)))
        val ready = RequestCardsUi(canAnswer = true)
        fun fill(request: SecretRequest, ui: RequestCardsUi = ready, drafts: SecretDrafts = SecretDrafts()) = fillPendingSecretRequest(listOf(entry(request)), "t", ui, drafts, key) != null
        assertTrue(fill(secret))
        assertFalse(fill(secret, RequestCardsUi()))
        assertFalse(fill(secret.copy(status = SecretRequestStatus.Saved)))
        assertFalse(fill(secret.copy(inherited = true)))
        assertFalse(fill(secret.copy(threadId = "u")))
        for (typed in listOf("typed", " ")) assertFalse(fill(secret, drafts = SecretDrafts().apply { this["s", ""] = typed }))
        assertFalse(fill(secret, RequestCardsUi(canAnswer = true, answers = mapOf(requestCardKey("t", "s") to RequestAnswerState.Sending(RequestAnswer.Accept)))))
        val drafts = SecretDrafts()
        assertTrue(fill(secret.copy(fields = listOf(SecretRequestField("user", "Email", secret = false), SecretRequestField("password", "Password"))), drafts = drafts))
        assertEquals("" to key, drafts["s", "user"] to drafts["s", "password"])
        val newest = SecretDrafts()
        val rows = listOf(entry(secret), entry(secret.copy(itemId = "s2")))
        assertSame(rows[1], fillPendingSecretRequest(rows, "t", ready, newest, key))
        assertEquals("" to key, newest["s", ""] to newest["s2", ""])
        assertNull("Folded into completed work", fillPendingSecretRequest(listOf(ConversationEntry.Work("r", listOf(entry(secret)), "Worked")), "t", ready, SecretDrafts(), key))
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
