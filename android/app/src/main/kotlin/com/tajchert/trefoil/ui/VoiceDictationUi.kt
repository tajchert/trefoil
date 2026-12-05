package com.tajchert.trefoil.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tajchert.trefoil.core.model.ClientState
import com.tajchert.trefoil.core.model.DictationLanguage
import com.tajchert.trefoil.core.model.TranscriptionHintInput
import com.tajchert.trefoil.core.model.buildTranscriptionPrompt
import com.tajchert.trefoil.core.model.insertTranscript
import com.tajchert.trefoil.core.session.ComposerDraftKey
import com.tajchert.trefoil.ui.adaptive.TfAdaptiveSheet
import com.tajchert.trefoil.ui.adaptive.TfIconButton
import com.tajchert.trefoil.ui.adaptive.focusRing
import com.tajchert.trefoil.ui.adaptive.handPointer
import com.tajchert.trefoil.voice.CredentialCheck
import com.tajchert.trefoil.voice.DictationController
import com.tajchert.trefoil.voice.DictationFailure
import com.tajchert.trefoil.voice.DictationState
import com.tajchert.trefoil.voice.Transcript
import com.tajchert.trefoil.voice.VoiceSettings
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * What composers need for voice dictation, provided once by the activity. Null (the default) leaves the mic out, as in
 * screenshot tests and previews that do not set it up.
 * [withMicrophone] runs its action once RECORD_AUDIO is granted (asking first when needed); [openSettings] shows the Voice input sheet.
 */
@Stable
internal class VoiceDictationUi(
    val controller: DictationController,
    val withMicrophone: (onGranted: () -> Unit) -> Unit,
    val openSettings: () -> Unit,
    val inserts: DictationInserts = DictationInserts(),
)

internal val LocalVoiceDictation = staticCompositionLocalOf<VoiceDictationUi?> { null }

/**
 * The composers on screen, by dictation target. A transcript goes to the most recently shown composer of its target; one with
 * no composer on screen (or whose composer cannot take it now) is left to the caller, which appends it to the stored draft.
 * Main thread only.
 */
internal class DictationInserts {
    private val byTarget = HashMap<String, MutableList<(String) -> Boolean>>()

    /** Registers [insert] for [target]; returns the call that removes it. [insert] returns false when it cannot take the text now. */
    fun register(target: String, insert: (String) -> Boolean): () -> Unit {
        byTarget.getOrPut(target) { mutableListOf() } += insert
        return { byTarget[target]?.let { list -> list.removeAll { it === insert }; if (list.isEmpty()) byTarget.remove(target) } }
    }

    /** True when a composer on screen took [transcript]. */
    fun deliver(transcript: Transcript): Boolean = byTarget[transcript.target]?.lastOrNull()?.invoke(transcript.text) ?: false
}

/**
 * Inserts [transcript] into the composer on screen for its target, or else appends it to that target's stored draft so nothing
 * is lost. Returns false only for a target that names no composer draft.
 */
internal fun routeTranscript(transcript: Transcript, inserts: DictationInserts, draftText: (ComposerDraftKey) -> String?, updateDraft: (ComposerDraftKey, String) -> Unit): Boolean {
    if (transcript.text.isBlank()) return true
    if (inserts.deliver(transcript)) return true
    val key = parseDictationTarget(transcript.target) ?: return false
    val current = draftText(key).orEmpty()
    updateDraft(key, insertTranscript(current, current.length, current.length, transcript.text).first)
    return true
}

/** Stable target string of a composer draft: the controller's opaque `target`, parsed back by [parseDictationTarget]. */
internal fun ComposerDraftKey.dictationTarget(): String = when (this) {
    is ComposerDraftKey.Reply -> "reply:${encodeTargetPart(environmentId)}:${encodeTargetPart(threadId)}"
    is ComposerDraftKey.NewThread -> "new:${encodeTargetPart(environmentId)}:${encodeTargetPart(projectId)}"
}

internal fun parseDictationTarget(target: String): ComposerDraftKey? {
    val parts = target.split(':')
    if (parts.size != 3) return null
    val environment = decodeTargetPart(parts[1])?.takeIf { it.isNotEmpty() } ?: return null
    val id = decodeTargetPart(parts[2])?.takeIf { it.isNotEmpty() } ?: return null
    return when (parts[0]) {
        "reply" -> ComposerDraftKey.Reply(environment, id)
        "new" -> ComposerDraftKey.NewThread(environment, id)
        else -> null
    }
}

private fun encodeTargetPart(value: String): String = URLEncoder.encode(value, "UTF-8")
private fun decodeTargetPart(value: String): String? = try { URLDecoder.decode(value, "UTF-8") } catch (_: IllegalArgumentException) { null }

/** Messages and file paths the hints may draw from; capped so a long thread never slows the tap. */
private const val HINT_MESSAGES = 20
private const val HINT_MESSAGE_CHARS = 4_000
private const val HINT_FILES = 60

/**
 * Thread context for the Whisper prompt of the composer [key]: its project, thread title and branch, the newest messages and
 * changed files of the selected thread, and the draft before the cursor. Conversation content: never logged.
 */
internal fun dictationHintInput(state: ClientState, key: ComposerDraftKey, draftBeforeCursor: String): TranscriptionHintInput = when (key) {
    is ComposerDraftKey.NewThread -> TranscriptionHintInput(
        projectTitle = state.projects.firstOrNull { it.id == key.projectId }?.title?.takeIf { it.isNotBlank() },
        draftBeforeCursor = draftBeforeCursor,
    )
    is ComposerDraftKey.Reply -> {
        val thread = state.threads.firstOrNull { it.id == key.threadId }
        val selected = state.selectedThreadId == key.threadId
        TranscriptionHintInput(
            projectTitle = thread?.let { t -> state.projects.firstOrNull { it.id == t.projectId } }?.title?.takeIf { it.isNotBlank() },
            threadTitle = thread?.title?.takeIf { it.isNotBlank() },
            branch = thread?.branch?.takeIf { it.isNotBlank() },
            recentMessages = if (!selected) emptyList() else state.messages.asReversed().asSequence()
                .filter { it.text.isNotBlank() }.take(HINT_MESSAGES).map { it.text.take(HINT_MESSAGE_CHARS) }.toList(),
            filePaths = if (!selected) emptyList() else state.checkpoints.asReversed().asSequence()
                .flatMap { it.files.asSequence() }.map { it.path }.filter { it.isNotBlank() }.distinct().take(HINT_FILES).toList(),
            draftBeforeCursor = draftBeforeCursor,
        )
    }
}

/** The Whisper prompt for a recording, or null when thread hints are off. */
internal fun dictationPrompt(settings: VoiceSettings, input: () -> TranscriptionHintInput): String? =
    if (settings.useThreadHints) buildTranscriptionPrompt(input(), settings.language) else null

internal fun dictationFailureMessage(failure: DictationFailure): String = when (failure) {
    DictationFailure.NotConfigured -> "Set up voice input to dictate."
    DictationFailure.Unauthorized -> "Cloudflare rejected the API token."
    DictationFailure.Network -> "Couldn't reach Cloudflare. Check your connection."
    DictationFailure.RateLimited -> "Cloudflare is busy. Try again in a moment."
    DictationFailure.Server -> "Cloudflare couldn't transcribe this clip."
    DictationFailure.TooShort -> "Too short to transcribe."
    DictationFailure.NoSpeech -> "No speech heard."
    DictationFailure.Recorder -> "Couldn't use the microphone."
}

/** Failures the Voice input settings fix. */
private val DictationFailure.needsSettings: Boolean get() = this == DictationFailure.NotConfigured || this == DictationFailure.Unauthorized

internal fun credentialCheckMessage(check: CredentialCheck): String = when (check) {
    CredentialCheck.Ok -> "Connected. Dictation is ready."
    CredentialCheck.MissingCredentials -> "Enter the account ID and an API token."
    CredentialCheck.Unauthorized -> "Cloudflare rejected this token. It needs Workers AI access."
    CredentialCheck.AccountNotFound -> "This token can't use Workers AI on that account ID."
    CredentialCheck.Network -> "Couldn't reach Cloudflare. Check your connection."
    CredentialCheck.Error -> "Cloudflare returned an error. Try again."
}

/** `m:ss` of a recording. */
internal fun dictationElapsed(elapsedMs: Long): String {
    val seconds = (elapsedMs.coerceAtLeast(0) / 1000).toInt()
    return "%d:%02d".format(seconds / 60, seconds % 60)
}

private enum class DictationPhase { Idle, Recording, Transcribing, Failed }

private fun DictationState.phase(): DictationPhase = when (this) {
    DictationState.Idle -> DictationPhase.Idle
    is DictationState.Recording -> DictationPhase.Recording
    is DictationState.Transcribing -> DictationPhase.Transcribing
    is DictationState.Failed -> DictationPhase.Failed
}

/**
 * A composer's action row: [idle] normally, the dictation bar (recording, transcribing or failed) while dictation for [target]
 * runs. Also registers [onInsert] so a transcript for [target] lands at this composer's cursor while it is on screen;
 * [onInsert] returns false when the composer cannot take it (the text then goes to the stored draft).
 */
@Composable
internal fun DictationActionRow(target: String?, onInsert: (String) -> Boolean, barModifier: Modifier = Modifier, idle: @Composable () -> Unit) {
    val ui = LocalVoiceDictation.current
    if (ui == null || target == null) { idle(); return }
    val latestInsert by rememberUpdatedState(onInsert)
    // A polite live region speaks "Transcript inserted" after each insertion; the tick re-arms it for the next one.
    var insertedTick by remember { mutableIntStateOf(0) }
    DisposableEffect(ui, target) {
        val remove = ui.inserts.register(target) { text -> latestInsert(text).also { if (it) insertedTick++ } }
        onDispose(remove)
    }
    var announcement by remember { mutableStateOf("") }
    LaunchedEffect(insertedTick) {
        if (insertedTick == 0) return@LaunchedEffect
        announcement = "Transcript inserted"
        delay(2_000)
        announcement = ""
    }
    val state by ui.controller.state.collectAsState()
    val active = state.takeIf { it.target == target && it !is DictationState.Idle }
    val reducedMotion = rememberAnimationsOff()
    Box {
        Box(Modifier.size(1.dp).semantics { liveRegion = LiveRegionMode.Polite; contentDescription = announcement })
        AnimatedContent(active?.phase() ?: DictationPhase.Idle, label = "dictation-row",
            transitionSpec = { fadeIn(tween(if (reducedMotion) 0 else 160)) togetherWith fadeOut(tween(if (reducedMotion) 0 else 100)) },
        ) { phase ->
            // The phase picks the layout; the values inside it (timer, level) read the latest state without re-running the transition.
            val current = state.takeIf { it.target == target }
            when (phase) {
                DictationPhase.Idle -> idle()
                DictationPhase.Recording -> (current as? DictationState.Recording)?.let { DictationRecordingBar(it, ui.controller, barModifier) } ?: idle()
                DictationPhase.Transcribing -> DictationTranscribingBar(ui.controller, barModifier)
                DictationPhase.Failed -> (current as? DictationState.Failed)?.let { DictationFailedBar(it, ui, barModifier) } ?: idle()
            }
        }
    }
}

/**
 * The mic in a composer's action row. Without settings it opens the Voice input sheet; otherwise it asks for the microphone
 * (once) and starts recording for [target] with a prompt built from [hints] at the tap. Disabled while [enabled] is false
 * (a read-only field) or while another composer dictates.
 */
@Composable
internal fun DictationMicButton(target: String?, enabled: Boolean, hints: () -> TranscriptionHintInput, modifier: Modifier = Modifier) {
    val ui = LocalVoiceDictation.current ?: return
    val c = Tf.colors
    val state by ui.controller.state.collectAsState()
    val settings by ui.controller.settings.collectAsState()
    val haptics = LocalHapticFeedback.current
    val busyElsewhere = (state is DictationState.Recording || state is DictationState.Transcribing) && state.target != target
    val on = enabled && target != null && !busyElsewhere
    val latestHints by rememberUpdatedState(hints)
    TfIconButton(
        TfIcons.Mic, "Start dictation",
        onClick = {
            if (target == null) return@TfIconButton
            if (!settings.configured) ui.openSettings()
            else ui.withMicrophone {
                haptics.performHapticFeedback(HapticFeedbackType.ToggleOn)
                ui.controller.start(target, dictationPrompt(ui.controller.settings.value, latestHints))
            }
        },
        modifier = modifier.size(48.dp).focusRing(CircleShape).semantics { if (busyElsewhere) stateDescription = "Dictating in another composer" },
        enabled = on, tint = if (on) c.muted else c.muted.copy(alpha = .4f), iconSize = 22.dp,
        tooltip = when { busyElsewhere -> "Dictating in another composer"; !settings.configured -> "Set up voice input"; else -> "Dictate" },
    )
}

/** Shared frame of the three bars: the action row's 48dp height, so the composer never jumps. */
@Composable
private fun DictationBarRow(modifier: Modifier, content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) {
    Row(modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 6.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp), content = content)
}

@Composable
private fun DictationRecordingBar(state: DictationState.Recording, controller: DictationController, modifier: Modifier) {
    val c = Tf.colors
    val haptics = LocalHapticFeedback.current
    DictationBarRow(modifier.testTag("dictation-recording")) {
        RecordingDot()
        Text("Recording", style = TrefoilType.meta, color = c.text, maxLines = 1, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        Text(dictationElapsed(state.elapsedMs), style = TrefoilType.mono.copy(fontSize = 13.sp, fontFeatureSettings = "tnum"), color = c.muted, maxLines = 1,
            modifier = Modifier.semantics { contentDescription = "Elapsed ${dictationElapsed(state.elapsedMs)}" })
        LevelMeter(state.level, Modifier.weight(1f).height(24.dp))
        TfIconButton(TfIcons.Close, "Cancel dictation", { controller.cancel() }, Modifier.size(48.dp), tint = c.muted, iconSize = 20.dp)
        Surface(shape = CircleShape, color = c.accent, contentColor = c.onAccent,
            modifier = Modifier.size(44.dp).focusRing(CircleShape).handPointer().semantics { contentDescription = "Stop dictation" },
            onClick = { haptics.performHapticFeedback(HapticFeedbackType.ToggleOff); controller.stop() }) {
            Box(contentAlignment = Alignment.Center) { Icon(TfIcons.Check, null, Modifier.size(22.dp)) }
        }
    }
}

@Composable
private fun DictationTranscribingBar(controller: DictationController, modifier: Modifier) {
    val c = Tf.colors
    DictationBarRow(modifier.testTag("dictation-transcribing")) {
        Box(Modifier.size(20.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(16.dp), color = c.accent, trackColor = c.s2, strokeWidth = 2.dp) }
        Text("Transcribing…", style = TrefoilType.meta, color = c.text, maxLines = 1, modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite })
        TfIconButton(TfIcons.Close, "Cancel transcription", { controller.cancel() }, Modifier.size(48.dp), tint = c.muted, iconSize = 20.dp)
    }
}

@Composable
private fun DictationFailedBar(state: DictationState.Failed, ui: VoiceDictationUi, modifier: Modifier) {
    val c = Tf.colors
    DictationBarRow(modifier.testTag("dictation-failed")) {
        Box(Modifier.size(20.dp), contentAlignment = Alignment.Center) { Icon(TfIcons.Mic, null, Modifier.size(18.dp), tint = c.red) }
        Text(dictationFailureMessage(state.failure), style = TrefoilType.meta, color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite })
        if (state.failure.needsSettings) TfPill("Settings", { ui.controller.dismiss(); ui.openSettings() }, Modifier.handPointer(), icon = TfIcons.Settings)
        else if (state.canRetry) TfPill("Retry", { ui.controller.retry() }, Modifier.handPointer(), icon = TfIcons.Refresh, contentDescription = "Retry transcription")
        TfIconButton(TfIcons.Close, "Dismiss", { ui.controller.dismiss() }, Modifier.size(48.dp), tint = c.muted, iconSize = 20.dp)
    }
}

/** A red dot that breathes while recording; steady when animations are off. */
@Composable
private fun RecordingDot() {
    val c = Tf.colors
    val alpha = if (rememberAnimationsOff()) 1f else {
        val pulse = rememberInfiniteTransition(label = "recording-dot")
        pulse.animateFloat(1f, .35f, infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "recording-alpha").value
    }
    Box(Modifier.size(20.dp), contentAlignment = Alignment.Center) { Box(Modifier.size(10.dp).alpha(alpha).background(c.red, CircleShape)) }
}

/** Bar shape of the level meter: fixed per-bar weights scaled by the input level, so it reads as a voice waveform. */
private val MeterShape = floatArrayOf(.35f, .55f, .8f, .6f, 1f, .75f, .5f, .9f, .65f, .4f, .7f, .95f, .6f, .45f, .8f, .55f, .3f, .5f)

/** Input level meter: bars centred on a line, scaled by [level] (0..1). Decorative for screen readers. */
@Composable
private fun LevelMeter(level: Float, modifier: Modifier) {
    val c = Tf.colors
    val animated by animateFloatAsState(level.coerceIn(0f, 1f), if (rememberAnimationsOff()) tween(0) else spring(stiffness = 600f), label = "dictation-level")
    val color = c.accent
    val idle = c.line
    Canvas(modifier.clearAndSetSemantics {}) {
        val bar = 3.dp.toPx()
        val gap = 3.dp.toPx()
        val count = ((size.width + gap) / (bar + gap)).toInt().coerceIn(1, 48)
        val total = count * bar + (count - 1) * gap
        val startX = (size.width - total) / 2f
        val minHeight = 3.dp.toPx()
        for (i in 0 until count) {
            val weight = MeterShape[i % MeterShape.size]
            val h = (minHeight + (size.height - minHeight) * animated * weight).coerceAtMost(size.height)
            drawRoundRect(if (animated * weight > .04f) color else idle, Offset(startX + i * (bar + gap), (size.height - h) / 2f), Size(bar, h), CornerRadius(bar / 2f))
        }
    }
}

/* ---------- Voice input settings ---------- */

/** The Voice input settings as a sheet (dialog on wide windows). */
@Composable
internal fun VoiceSettingsSheet(controller: DictationController, onDismiss: () -> Unit) {
    TfAdaptiveSheet(onDismiss, dialogMaxWidth = 520.dp) {
        VoiceSettingsContent(controller, onDismiss, Modifier.verticalScroll(rememberScrollState()))
    }
}

/**
 * Cloudflare account and token, language and thread hints. The token field never shows the stored token: blank keeps it.
 * Test saves what is typed, then checks it against Cloudflare. [initialCheck] seeds the result line (screenshots).
 */
@Composable
internal fun VoiceSettingsContent(controller: DictationController, onDismiss: () -> Unit, modifier: Modifier = Modifier, initialCheck: CredentialCheck? = null) {
    val c = Tf.colors
    val settings by controller.settings.collectAsState()
    var accountId by rememberSaveable { mutableStateOf(settings.accountId) }
    // The token is a secret: plain remember, so it never lands in the saved-instance bundle.
    var token by remember { mutableStateOf("") }
    var language by rememberSaveable { mutableStateOf(settings.language) }
    var useHints by rememberSaveable { mutableStateOf(settings.useThreadHints) }
    var check by remember { mutableStateOf(initialCheck) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    suspend fun save(tokenValue: String? = token.trim().ifEmpty { null }) {
        controller.saveSettings(accountId.trim(), tokenValue, language, useHints)
        if (tokenValue != null) token = ""
    }
    Column(modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, bottom = 20.dp)) {
        Row(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Voice input", style = MaterialTheme.typography.headlineSmall, color = c.text, modifier = Modifier.weight(1f).semantics { heading() })
            TfIconButton(TfIcons.Close, "Close", onDismiss, Modifier.size(48.dp), tint = c.text)
        }
        Column(Modifier.padding(end = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Dictate into any composer. Audio goes to Cloudflare Workers AI (Whisper) on your own account and is deleted once transcribed.",
                style = TrefoilType.preview, color = c.muted)
            Text("CLOUDFLARE", style = TrefoilType.section, color = c.muted, modifier = Modifier.padding(top = 4.dp))
            OutlinedTextField(accountId, { accountId = it; check = null }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Account ID") },
                textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = MonoFamily, fontSize = 15.sp), shape = TfFieldShape, colors = tfFieldColors(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false))
            OutlinedTextField(token, { token = it; check = null }, Modifier.fillMaxWidth(), singleLine = true, label = { Text(if (settings.hasToken) "API token · saved" else "API token") },
                placeholder = { if (settings.hasToken) Text("Saved · leave blank to keep") },
                visualTransformation = PasswordVisualTransformation(), shape = TfFieldShape, colors = tfFieldColors(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                trailingIcon = if (settings.hasToken && token.isEmpty()) ({ Icon(TfIcons.Check, "Token saved", Modifier.size(18.dp), tint = c.accent) }) else null)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Create a token at dash.cloudflare.com → My Profile → API Tokens → “Workers AI” template. The account ID is on the Workers AI overview.",
                    style = TrefoilType.meta, color = c.muted, modifier = Modifier.weight(1f))
                if (settings.hasToken) TextButton(onClick = { scope.launch { busy = true; try { save(tokenValue = ""); check = null } finally { busy = false } } }, enabled = !busy,
                    modifier = Modifier.handPointer()) { Text("Remove token", color = c.red) }
            }
            Text("LANGUAGE", style = TrefoilType.section, color = c.muted, modifier = Modifier.padding(top = 4.dp))
            val languages = listOf(DictationLanguage.Auto to "Auto", DictationLanguage.Polish to "Polski", DictationLanguage.English to "English")
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                languages.forEachIndexed { index, (option, label) ->
                    SegmentedButton(
                        selected = language == option, onClick = { language = option }, shape = SegmentedButtonDefaults.itemShape(index, languages.size), icon = {},
                        modifier = Modifier.heightIn(min = 48.dp).handPointer(),
                        colors = SegmentedButtonDefaults.colors(
                            activeContainerColor = c.accentSoft, activeContentColor = c.accent, activeBorderColor = c.accent.copy(alpha = .45f),
                            inactiveContainerColor = Color.Transparent, inactiveContentColor = c.text, inactiveBorderColor = c.line,
                        ),
                        label = { Text(label, maxLines = 1) },
                    )
                }
            }
            Text(if (language == DictationLanguage.Auto) "Auto follows Polish and English, even mixed in one sentence." else "Every clip is transcribed as ${if (language == DictationLanguage.Polish) "Polish" else "English"}.",
                style = TrefoilType.meta, color = c.muted)
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).handPointer()
                .toggleable(useHints, role = Role.Switch, onValueChange = { useHints = it }).padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f)) {
                    Text("Use thread context as hints", style = TrefoilType.rowTitle.copy(fontSize = 15.sp), color = c.text)
                    Text("Sends file and code names from the open thread so Whisper spells them right.", style = TrefoilType.meta, color = c.muted)
                }
                Switch(useHints, null, colors = SwitchDefaults.colors(checkedTrackColor = c.accent, checkedThumbColor = c.onAccent, uncheckedTrackColor = c.s2, uncheckedBorderColor = c.line, uncheckedThumbColor = c.muted))
            }
            check?.let { result ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
                    Box(Modifier.size(8.dp).background(if (result == CredentialCheck.Ok) c.green else c.red, CircleShape))
                    Text(credentialCheckMessage(result), style = TrefoilType.meta, color = c.text)
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically) {
                if (busy) CircularProgressIndicator(Modifier.size(18.dp), color = c.accent, trackColor = c.s2, strokeWidth = 2.dp)
                OutlinedButton(onClick = { scope.launch { busy = true; try { save(); check = controller.verifyCredentials() } finally { busy = false } } },
                    enabled = !busy && accountId.isNotBlank() && (settings.hasToken || token.isNotBlank()), modifier = Modifier.heightIn(min = 48.dp).handPointer(),
                    border = androidx.compose.foundation.BorderStroke(1.dp, c.line), colors = ButtonDefaults.outlinedButtonColors(contentColor = c.text)) { Text("Test") }
                Button(onClick = { scope.launch { busy = true; try { save(); onDismiss() } finally { busy = false } } }, enabled = !busy,
                    modifier = Modifier.heightIn(min = 48.dp).handPointer(), colors = ButtonDefaults.buttonColors(containerColor = c.accent, contentColor = c.onAccent)) { Text("Save") }
            }
        }
    }
}

