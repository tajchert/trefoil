package com.tajchert.trefoil.screenshots

import android.content.res.Configuration
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import com.android.tools.screenshot.PreviewTest
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import com.tajchert.trefoil.core.model.ClientState
import com.tajchert.trefoil.core.model.ComposerMenuItem
import com.tajchert.trefoil.core.model.ComposerTriggerKind
import com.tajchert.trefoil.core.model.ProviderSkill
import com.tajchert.trefoil.core.model.ProviderSlashCommand
import com.tajchert.trefoil.ui.ComposerCommandMenu
import com.tajchert.trefoil.core.model.ConversationMessage
import com.tajchert.trefoil.core.model.ConversationRun
import com.tajchert.trefoil.core.model.RunResume
import com.tajchert.trefoil.ui.ForkReply
import com.tajchert.trefoil.ui.LocalForkReply
import com.tajchert.trefoil.ui.MessageRow
import com.tajchert.trefoil.core.model.PromptSuggestion
import com.tajchert.trefoil.ui.PromptSuggestionUi
import com.tajchert.trefoil.ui.adaptive.LocalCompactHeight
import com.tajchert.trefoil.ui.ConversationComposer
import com.tajchert.trefoil.ui.LocalVoiceDictation
import com.tajchert.trefoil.ui.VoiceDictationUi
import com.tajchert.trefoil.ui.VoiceSettingsContent
import com.tajchert.trefoil.ui.dictationTarget
import com.tajchert.trefoil.core.model.DictationLanguage
import com.tajchert.trefoil.core.model.ProviderInstance
import com.tajchert.trefoil.core.session.ComposerDraftKey
import com.tajchert.trefoil.voice.CredentialCheck
import com.tajchert.trefoil.voice.DictationController
import com.tajchert.trefoil.voice.DictationFailure
import com.tajchert.trefoil.voice.DictationState
import com.tajchert.trefoil.voice.Transcript
import com.tajchert.trefoil.voice.VoiceSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow

private val fx = ConversationFixtures

@Composable
private fun Composer(state: ClientState, text: String = "", dark: Boolean = false, stopPending: Boolean = false, compactHeight: Boolean = false, hint: PromptSuggestionUi = PromptSuggestionUi()) {
    PinnedTheme(darkTheme = dark) {
        Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.background) {
            CompositionLocalProvider(LocalCompactHeight provides compactHeight) {
                ConversationComposer(state, null, text, {}, false, stopPending, {}, {}, { _, _ -> }, stop = {}, onSend = {},
                    onCancelQueued = {}, onSteerQueued = {}, onResumeQueue = { _, _ -> }, promptSuggestions = hint)
            }
        }
    }
}

/** The hint shows from the first frame here (no 350 ms wait), since a render has no time for the delay. */
private val shownNow = PromptSuggestionUi(appearDelayMs = 0)
/** An idle thread whose latest run completed and left [text] as the predicted next message (what `offeredPromptSuggestion` requires). */
private fun suggesting(text: String): ClientState {
    val chat = fx.chatState()
    return chat.copy(
        threads = chat.threads.map { if (it.id == chat.selectedThreadId) it.copy(latestRunId = "run-fixture") else it },
        runs = listOf(ConversationRun("run-fixture", "completed", startedAt = "2026-11-24T10:00:00Z", completedAt = "2026-11-24T10:01:00Z", ordinal = 1)),
        promptSuggestion = PromptSuggestion("run-fixture", text),
    )
}
private const val ShortSuggestion = "Now add tests for it."
private const val LongSuggestion = "Looks good. Can you also update the README to describe the new setting, add a short note to the changelog, and then open a pull request against main?"

/** Running, nothing typed: the primary button is Stop. */
@PreviewTest
@Preview(showBackground = true, widthDp = 400)
@Composable
fun Composer_RunningEmpty_Stop_Light() = Composer(fx.steerableState())

@PreviewTest
@Preview(showBackground = true, widthDp = 400, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun Composer_RunningEmpty_Stop_Dark() = Composer(fx.steerableState(), dark = true)

/** Running, text typed, the turn accepts steering: Steer is the default action. */
@PreviewTest
@Preview(showBackground = true, widthDp = 400)
@Composable
fun Composer_RunningText_Steer_Light() = Composer(fx.steerableState(), "Use the existing helper instead.")

@PreviewTest
@Preview(showBackground = true, widthDp = 400, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun Composer_RunningText_Steer_Dark() = Composer(fx.steerableState(), "Use the existing helper instead.", dark = true)

/** Running, text typed, steering unavailable: only Queue. */
@PreviewTest
@Preview(showBackground = true, widthDp = 400)
@Composable
fun Composer_RunningText_QueueOnly_Light() = Composer(fx.workingState(), "Then open the PR.")

@PreviewTest
@Preview(showBackground = true, widthDp = 400, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun Composer_RunningText_QueueOnly_Dark() = Composer(fx.workingState(), "Then open the PR.", dark = true)

/** Follow-ups waiting behind the running turn. */
@PreviewTest
@Preview(showBackground = true, widthDp = 400)
@Composable
fun Composer_QueuedStrip_Light() = Composer(fx.queuedState())

@PreviewTest
@Preview(showBackground = true, widthDp = 400, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun Composer_QueuedStrip_Dark() = Composer(fx.queuedState(), dark = true)

/** A Stop held the queue: "Queue paused" with Resume; Send now needs an active run that accepts steering, or none. */
@PreviewTest
@Preview(showBackground = true, widthDp = 400)
@Composable
fun Composer_QueuePaused_Light() = Composer(fx.heldQueueState())

@PreviewTest
@Preview(showBackground = true, widthDp = 400, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun Composer_QueuePaused_Dark() = Composer(fx.heldQueueState(), dark = true)

/** Six queued follow-ups: capped at about three rows, scrolling inside the strip; the editor and Stop stay on screen. */
@PreviewTest
@Preview(showBackground = true, widthDp = 400)
@Composable
fun Composer_LongQueue_Light() = Composer(fx.longQueueState())

@PreviewTest
@Preview(showBackground = true, widthDp = 400, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun Composer_LongQueue_Dark() = Composer(fx.longQueueState(), dark = true)

/** Queue held with no listed rows (held automatic wakes): "Queue paused" with Resume still shows. */
@PreviewTest
@Preview(showBackground = true, widthDp = 400)
@Composable
fun Composer_QueueHeldNoRows_Light() = Composer(fx.heldNoRowsState())

@PreviewTest
@Preview(showBackground = true, widthDp = 400, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun Composer_QueueHeldNoRows_Dark() = Composer(fx.heldNoRowsState(), dark = true)

/** Prompt suggestion in the empty composer: a muted sparkle, the predicted next message and an accept pill; one line keeps the field's height. */
@PreviewTest
@Preview(showBackground = true, widthDp = 400)
@Composable
fun Composer_Suggestion_OneLine_Light() = Composer(suggesting(ShortSuggestion), hint = shownNow)

@PreviewTest
@Preview(showBackground = true, widthDp = 400, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun Composer_Suggestion_OneLine_Dark() = Composer(suggesting(ShortSuggestion), dark = true, hint = shownNow)

/** A long suggestion wraps to two lines and ends in an ellipsis; the text stays clear of the pill. */
@PreviewTest
@Preview(showBackground = true, widthDp = 400)
@Composable
fun Composer_Suggestion_TwoLines_Light() = Composer(suggesting(LongSuggestion), hint = shownNow)

@PreviewTest
@Preview(showBackground = true, widthDp = 400, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun Composer_Suggestion_TwoLines_Dark() = Composer(suggesting(LongSuggestion), dark = true, hint = shownNow)

/** Compact height (landscape phone): one line at most. */
@PreviewTest
@Preview(showBackground = true, widthDp = 400)
@Composable
fun Composer_Suggestion_Compact_Light() = Composer(suggesting(LongSuggestion), compactHeight = true, hint = shownNow)

/** Before the hint has been stable for 350 ms the field still shows its placeholder. */
@PreviewTest
@Preview(showBackground = true, widthDp = 400)
@Composable
fun Composer_Suggestion_Pending_Light() = Composer(suggesting(ShortSuggestion))

/** A [DictationController] frozen in one state, for rendering the composer's dictation states. */
private class FakeDictationController(state: DictationState, settings: VoiceSettings = ConfiguredVoice) : DictationController {
    override val state: StateFlow<DictationState> = MutableStateFlow(state)
    override val settings: StateFlow<VoiceSettings> = MutableStateFlow(settings)
    override val transcripts: Flow<Transcript> = emptyFlow()
    override fun start(target: String, prompt: String?) = Unit
    override fun stop() = Unit
    override fun cancel() = Unit
    override fun retry() = Unit
    override fun dismiss() = Unit
    override suspend fun saveSettings(accountId: String, token: String?, language: DictationLanguage, useThreadHints: Boolean) = Unit
    override suspend fun verifyCredentials(): CredentialCheck = CredentialCheck.Ok
}

private val ConfiguredVoice = VoiceSettings(accountId = "4f1c0e2b9a7d4c3e8b6a5d2f1e0c9b8a", hasToken = true, language = DictationLanguage.Auto, useThreadHints = true)

/** The idle chat's reply composer as the dictation target. */
private fun chatTarget(): String {
    val state = fx.chatState()
    return ComposerDraftKey.Reply(state.environment!!.id, state.selectedThreadId!!).dictationTarget()
}

@Composable
private fun DictatingComposer(state: (String) -> DictationState, text: String = "", dark: Boolean = false) {
    val controller = FakeDictationController(state(chatTarget()))
    CompositionLocalProvider(LocalVoiceDictation provides VoiceDictationUi(controller, { it() }, {})) { Composer(fx.chatState(), text, dark) }
}

/** Idle with voice input set up: the mic sits between the pickers and Send. */
@PreviewTest
@Preview(showBackground = true, widthDp = 400)
@Composable
fun Composer_Dictation_Mic_Light() = DictatingComposer({ DictationState.Idle }, "Rename the helper in ")

@PreviewTest
@Preview(showBackground = true, widthDp = 400, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun Composer_Dictation_Mic_Dark() = DictatingComposer({ DictationState.Idle }, "Rename the helper in ", dark = true)

/** Recording: a red dot, the timer and the input level replace the action row; cancel and stop on the right. */
@PreviewTest
@Preview(showBackground = true, widthDp = 400)
@Composable
fun Composer_Dictation_Recording_Light() = DictatingComposer({ DictationState.Recording(it, elapsedMs = 14_200, level = .62f) }, "Rename the helper in ")

@PreviewTest
@Preview(showBackground = true, widthDp = 400, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun Composer_Dictation_Recording_Dark() = DictatingComposer({ DictationState.Recording(it, elapsedMs = 14_200, level = .62f) }, "Rename the helper in ", dark = true)

/** Transcribing: a spinner and cancel. */
@PreviewTest
@Preview(showBackground = true, widthDp = 400)
@Composable
fun Composer_Dictation_Transcribing_Light() = DictatingComposer({ DictationState.Transcribing(it) }, "Rename the helper in ")

@PreviewTest
@Preview(showBackground = true, widthDp = 400, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun Composer_Dictation_Transcribing_Dark() = DictatingComposer({ DictationState.Transcribing(it) }, "Rename the helper in ", dark = true)

/** A retryable failure keeps the audio: the message, Retry and dismiss. */
@PreviewTest
@Preview(showBackground = true, widthDp = 400)
@Composable
fun Composer_Dictation_Failed_Light() = DictatingComposer({ DictationState.Failed(it, DictationFailure.Network, canRetry = true) }, "Rename the helper in ")

@PreviewTest
@Preview(showBackground = true, widthDp = 400, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun Composer_Dictation_Failed_Dark() = DictatingComposer({ DictationState.Failed(it, DictationFailure.Network, canRetry = true) }, "Rename the helper in ", dark = true)

/** A failed clip of a conversation no longer on screen: any composer shows it, labelled, with Retry and dismiss. */
private val OtherConversation = ComposerDraftKey.Reply("env", "another-thread").dictationTarget()

@PreviewTest
@Preview(showBackground = true, widthDp = 400)
@Composable
fun Composer_Dictation_FailedElsewhere_Light() = DictatingComposer({ DictationState.Failed(OtherConversation, DictationFailure.Network, canRetry = true) }, "Rename the helper in ")

@PreviewTest
@Preview(showBackground = true, widthDp = 400, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun Composer_Dictation_FailedElsewhere_Dark() = DictatingComposer({ DictationState.Failed(OtherConversation, DictationFailure.Network, canRetry = true) }, "Rename the helper in ", dark = true)

@Composable
private fun VoiceSettings(dark: Boolean) {
    PinnedTheme(darkTheme = dark) {
        Surface(Modifier.fillMaxWidth(), color = com.tajchert.trefoil.ui.Tf.colors.sheet) {
            VoiceSettingsContent(FakeDictationController(DictationState.Idle), {}, initialCheck = CredentialCheck.Ok)
        }
    }
}

/** Voice input settings with a saved token and a passed Test. */
@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 760)
@Composable
fun VoiceSettings_Saved_Light() = VoiceSettings(dark = false)

@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 760, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun VoiceSettings_Saved_Dark() = VoiceSettings(dark = true)

// "/" and "$" completion. Skills carry no scope, so every one shows the same icon whatever the core resolves.
private val slashItems = listOf(
    ComposerMenuItem.Model, ComposerMenuItem.SideChat("side"), ComposerMenuItem.SideChat("btw"),
    ComposerMenuItem.Command(ProviderSlashCommand("compact", description = "Summarize the conversation to free up context")),
    ComposerMenuItem.Command(ProviderSlashCommand("review", inputHint = "<what to review>")),
    ComposerMenuItem.Skill(ProviderSkill("pdf", "/skills/pdf/SKILL.md", displayName = "PDF tools", shortDescription = "Read, fill and merge PDF files")),
    ComposerMenuItem.Skill(ProviderSkill("frontend-design", "/skills/frontend-design/SKILL.md", description = "Build distinctive, production-grade interfaces")),
)
private val skillItems = listOf(
    ComposerMenuItem.Skill(ProviderSkill("pdf", "/skills/pdf/SKILL.md", displayName = "PDF tools", shortDescription = "Read, fill and merge PDF files")),
    ComposerMenuItem.Skill(ProviderSkill("frontend-design", "/skills/frontend-design/SKILL.md", description = "Build distinctive, production-grade interfaces")),
    ComposerMenuItem.Skill(ProviderSkill("a-skill-with-a-very-long-name-that-has-to-truncate", "/skills/long/SKILL.md", shortDescription = "Its description is muted and cut to one line as well")),
)

@Composable
private fun CommandMenu(kind: ComposerTriggerKind, items: List<ComposerMenuItem>, loading: Boolean = false, dark: Boolean = false) {
    PinnedTheme(darkTheme = dark) {
        Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.background) {
            ComposerCommandMenu(kind, items, loading, {}, Modifier.padding(12.dp))
        }
    }
}

/** Slash menu: built-ins, provider commands, then skills; capped at 180dp so it scrolls. */
@PreviewTest
@Preview(showBackground = true, widthDp = 400)
@Composable
fun Composer_CommandMenu_Slash_Light() = CommandMenu(ComposerTriggerKind.Slash, slashItems)

@PreviewTest
@Preview(showBackground = true, widthDp = 400, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun Composer_CommandMenu_Slash_Dark() = CommandMenu(ComposerTriggerKind.Slash, slashItems, dark = true)

/** `$` menu: skills only, with no "skill:" prefix. */
@PreviewTest
@Preview(showBackground = true, widthDp = 400)
@Composable
fun Composer_CommandMenu_Skills_Light() = CommandMenu(ComposerTriggerKind.Skill, skillItems)

@PreviewTest
@Preview(showBackground = true, widthDp = 400, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun Composer_CommandMenu_Skills_Dark() = CommandMenu(ComposerTriggerKind.Skill, skillItems, dark = true)

@PreviewTest
@Preview(showBackground = true, widthDp = 400)
@Composable
fun Composer_CommandMenu_Empty_Light() = CommandMenu(ComposerTriggerKind.Slash, emptyList())

@PreviewTest
@Preview(showBackground = true, widthDp = 400, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun Composer_CommandMenu_Empty_Dark() = CommandMenu(ComposerTriggerKind.Skill, emptyList(), dark = true)

/** The catalog is still being fetched and nothing matches yet. */
@PreviewTest
@Preview(showBackground = true, widthDp = 400)
@Composable
fun Composer_CommandMenu_Loading_Light() = CommandMenu(ComposerTriggerKind.Slash, emptyList(), loading = true)

@PreviewTest
@Preview(showBackground = true, widthDp = 400, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun Composer_CommandMenu_Loading_Dark() = CommandMenu(ComposerTriggerKind.Slash, emptyList(), loading = true, dark = true)

/** The thread's last run was stopped: the empty composer's button resumes it. */
@PreviewTest
@Preview(showBackground = true, widthDp = 400)
@Composable
fun Composer_Resume_Light() = Composer(fx.chatState().copy(runResume = RunResume("run-fixture")))

@PreviewTest
@Preview(showBackground = true, widthDp = 400, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun Composer_Resume_Dark() = Composer(fx.chatState().copy(runResume = RunResume("run-fixture")), dark = true)

/** `/fo` typed where the thread can be forked. */
@PreviewTest
@Preview(showBackground = true, widthDp = 400)
@Composable
fun Composer_CommandMenu_Fork_Light() = CommandMenu(ComposerTriggerKind.Slash, listOf(ComposerMenuItem.Fork))

@PreviewTest
@Preview(showBackground = true, widthDp = 400, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun Composer_CommandMenu_Fork_Dark() = CommandMenu(ComposerTriggerKind.Slash, listOf(ComposerMenuItem.Fork), dark = true)

@Composable
private fun ForkableReply(dark: Boolean) = PinnedTheme(darkTheme = dark) {
    Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.background) {
        CompositionLocalProvider(LocalForkReply provides ForkReply("a1", enabled = true, onFork = {})) {
            Column(Modifier.padding(16.dp)) { MessageRow(ConversationMessage("a1", "assistant", "The tests pass now."), stacked = false, showMetadata = true, readAloud = null) }
        }
    }
}

/** The last completed reply carries the fork button after its other actions. */
@PreviewTest
@Preview(showBackground = true, widthDp = 400)
@Composable
fun Conversation_ForkableReply_Light() = ForkableReply(dark = false)

@PreviewTest
@Preview(showBackground = true, widthDp = 400, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun Conversation_ForkableReply_Dark() = ForkableReply(dark = true)

/** A second account on the model's driver: the model pill badges the one it runs on. */
@PreviewTest
@Preview(showBackground = true, widthDp = 400)
@Composable
fun Composer_AccountBadge_Light() = Composer(fx.chatState().copy(providers = listOf(
    ProviderInstance("codex", "codex", accentColor = "#2F6FEB"), ProviderInstance("codex_work", "codex", displayName = "Work"))))
