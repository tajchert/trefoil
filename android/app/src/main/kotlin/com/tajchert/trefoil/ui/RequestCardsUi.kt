/* Secret and feedback request cards adapted from T3 Code mobile `features/threads/{SecretRequestCard,FeedbackRequestCard}.tsx`
 * (MIT). Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentDataType
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDataType
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.tajchert.trefoil.core.model.FeedbackPreview
import com.tajchert.trefoil.core.model.FeedbackRequest
import com.tajchert.trefoil.core.model.FeedbackTrace
import com.tajchert.trefoil.core.model.RequestCardDisplay
import com.tajchert.trefoil.core.model.SecretRequest
import com.tajchert.trefoil.core.model.SecretRequestAnswer
import com.tajchert.trefoil.core.model.SecretRequestInput
import com.tajchert.trefoil.core.model.SecretRequestStatus
import com.tajchert.trefoil.core.model.ThreadTarget
import com.tajchert.trefoil.core.model.ToolActivity
import com.tajchert.trefoil.core.model.conversationHint
import com.tajchert.trefoil.core.model.display
import com.tajchert.trefoil.core.model.fields
import com.tajchert.trefoil.core.model.inputs
import com.tajchert.trefoil.core.model.lines
import com.tajchert.trefoil.core.model.link
import com.tajchert.trefoil.core.model.preview
import com.tajchert.trefoil.core.model.privacyLabel
import com.tajchert.trefoil.core.model.privacyNote
import com.tajchert.trefoil.core.model.saveAnswer
import com.tajchert.trefoil.core.model.summary
import com.tajchert.trefoil.ui.adaptive.handPointer

/** What the user answered: saved the secret or sent the report ([Accept]), or declined. */
enum class RequestAnswer { Accept, Decline }

/** Where an answer to a request card stands. Never holds what was typed. */
sealed interface RequestAnswerState {
    data class Sending(val answer: RequestAnswer) : RequestAnswerState
    /** The server confirmed it; the thread shows it once its item updates. */
    data class Accepted(val answer: RequestAnswer) : RequestAnswerState
    data class Failed(val message: String) : RequestAnswerState
    /** It may or may not have reached the server. */
    data object Unknown : RequestAnswerState
}

internal fun requestCardKey(threadId: String, itemId: String): String = "$threadId\u0000$itemId"

/**
 * Request cards as the conversation sees them. Without [canAnswer] a pending card takes no input and shows [blockedReason].
 * [answers] are by [requestCardKey]; each answer is sent once, only to [target], the thread these cards belong to.
 */
@Immutable
class RequestCardsUi(
    val canAnswer: Boolean = false,
    val blockedReason: String? = null,
    val answers: Map<String, RequestAnswerState> = emptyMap(),
    val onAnswerSecret: (SecretRequest, SecretRequestAnswer) -> Unit = { _, _ -> },
    val onAnswerFeedback: (FeedbackRequest, send: Boolean, includeConversation: Boolean) -> Unit = { _, _, _ -> },
    val target: ThreadTarget? = null,
) {
    /** For the conversation showing [threadId]: no answers until its rows are [fresh] (cached ones may be long settled), or when they belong elsewhere. */
    internal fun forConversation(environmentId: String?, threadId: String?, fresh: Boolean): RequestCardsUi {
        val elsewhere = target != null && (target.environmentId != environmentId || target.threadId != threadId)
        if (!elsewhere && (fresh || !canAnswer)) return this
        return RequestCardsUi(blockedReason = blockedReason ?: "Catching up with this thread…", answers = if (elsewhere) emptyMap() else answers, target = target)
    }
}

/** The read-only inspector shows the cards and leaves answering to the thread itself. */
internal val InspectorRequestCards = RequestCardsUi(blockedReason = "Open the thread full screen to answer.")

val LocalRequestCards = staticCompositionLocalOf { RequestCardsUi() }

/**
 * Secrets typed into one conversation's cards. Memory only: never saved state, a draft or a preference. Held above the message
 * list so scrolling a card away keeps them, and dropped on answering and when the conversation leaves.
 */
@Stable
class SecretDrafts {
    private val values = mutableStateMapOf<Pair<String, String>, String>()
    operator fun get(itemId: String, key: String): String = values[itemId to key].orEmpty()
    operator fun set(itemId: String, key: String, value: String) { if (value.isEmpty()) values.remove(itemId to key) else values[itemId to key] = value }
    fun clear(itemId: String) { values.keys.filter { it.first == itemId }.forEach(values::remove) }
    fun clear() = values.clear()
    override fun toString() = "SecretDrafts(redacted)"
}

/** The [SecretDrafts] of one conversation, cleared when it leaves. */
@Composable
internal fun rememberSecretDrafts(environmentId: String?, threadId: String?): SecretDrafts {
    val drafts = remember(environmentId, threadId) { SecretDrafts() }
    DisposableEffect(drafts) { onDispose { drafts.clear() } }
    return drafts
}

internal val LocalSecretDrafts = staticCompositionLocalOf { SecretDrafts() }

/** Whether [ToolActivity] draws as a request card instead of a work row. */
internal val ToolActivity.isRequestCard: Boolean get() = secretRequest != null || feedbackRequest != null

@Composable
internal fun RequestCard(activity: ToolActivity) {
    activity.secretRequest?.let { SecretRequestCard(it, LocalRequestCards.current, LocalSecretDrafts.current) }
    activity.feedbackRequest?.let { FeedbackRequestCard(it, LocalRequestCards.current) }
}

/** What a card shows: the server's status, or an answer it already confirmed while the item update is on its way. */
private fun shown(display: RequestCardDisplay, answer: RequestAnswerState?, accepted: String, declined: String): RequestCardDisplay =
    if (display == RequestCardDisplay.Pending && answer is RequestAnswerState.Accepted)
        (answer.answer == RequestAnswer.Accept).let { RequestCardDisplay.Answered(it, if (it) accepted else declined) }
    else display

/** An agent's ask for a secret: pending, the user types it or declines; answered, one line that never shows the value. */
@Composable
internal fun SecretRequestCard(request: SecretRequest, ui: RequestCardsUi, drafts: SecretDrafts) {
    val answer = ui.answers[requestCardKey(request.threadId, request.itemId)]
    val tag = "secret-request:${request.itemId}"
    // Answered elsewhere while a value was typed here: drop it.
    if (request.status != SecretRequestStatus.Pending) DisposableEffect(request.itemId) { drafts.clear(request.itemId); onDispose {} }
    when (val display = shown(request.display(), answer, "Saved securely and kept private", "Declined")) {
        RequestCardDisplay.Pending -> PendingSecretRequest(request, ui, drafts, answer, tag)
        else -> AnsweredRow(request.label, display, Modifier.testTag(tag))
    }
}

@Composable
private fun PendingSecretRequest(request: SecretRequest, ui: RequestCardsUi, drafts: SecretDrafts, answer: RequestAnswerState?, tag: String) {
    val c = Tf.colors
    val uriHandler = LocalUriHandler.current
    val sending = answer as? RequestAnswerState.Sending
    val link = remember(request) { request.link() }
    var showPrivacy by remember(request.itemId) { mutableStateOf(false) }
    CardFrame(tag, request.label) {
        if (request.reason.isNotBlank()) SelectionContainer { Text(request.reason, style = MaterialTheme.typography.bodySmall, color = c.muted) }
        if (link != null) Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            HandoffButton("Open ${link.host}", { runCatching { uriHandler.openUri(link.href) } }, enabled = true, primary = false)
            if (request.url != null) SelectionContainer { Text(link.href, style = TrefoilType.meta.copy(fontFamily = MonoFamily), color = c.muted) }
        }
        if (sending != null) SendingRow(if (sending.answer == RequestAnswer.Accept) "Saving…" else "Declining…")
        else {
            if (ui.canAnswer) {
                val inputs = remember(request) { request.inputs() }
                val save = {
                    // Out of the field before it goes on the wire; a failed answer is typed again.
                    request.saveAnswer { drafts[request.itemId, it] }?.let { drafts.clear(request.itemId); ui.onAnswerSecret(request, it) }
                    Unit
                }
                inputs.forEachIndexed { index, input ->
                    SecretField(input, showLabel = request.fields != null, drafts[request.itemId, input.key], { drafts[request.itemId, input.key] = it },
                        last = index == inputs.lastIndex, onDone = save, tag = "secret-field:${request.itemId}:${input.key}")
                }
                AnswerOutcome(answer, "Your answer may not have reached T3. If this request is still open after reconnecting, answer it again.")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HandoffButton("Save securely", save, enabled = request.saveAnswer { drafts[request.itemId, it] } != null, primary = true)
                    HandoffButton("Decline", { drafts.clear(request.itemId); ui.onAnswerSecret(request, SecretRequestAnswer.Decline) }, enabled = true, primary = false)
                }
            } else {
                AnswerOutcome(answer, "Your answer may not have reached T3. If this request is still open after reconnecting, answer it again.")
                ui.blockedReason?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = c.muted) }
            }
        }
        // T3 keeps the note behind a tap.
        Row(Modifier.clip(RoundedCornerShape(8.dp)).handPointer().clickable(role = Role.Button) { showPrivacy = !showPrivacy }
            .semantics { stateDescription = if (showPrivacy) "Expanded" else "Collapsed" }.heightIn(min = 32.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(TfIcons.Lock, null, Modifier.size(12.dp), tint = c.muted)
            Text(if (showPrivacy) request.privacyNote else request.privacyLabel, style = TrefoilType.meta, color = c.muted)
        }
    }
}

/** One value: masked with a Show toggle when secret. No autocorrect, no autofill or offer to save it, never in saved state. */
@Composable
private fun SecretField(input: SecretRequestInput, showLabel: Boolean, value: String, onValue: (String) -> Unit, last: Boolean, onDone: () -> Unit, tag: String) {
    val c = Tf.colors
    var revealed by remember(input.key) { mutableStateOf(false) }
    // Masked again before the app can be seen in Recents.
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { revealed = false }
    val masked = input.secret && !revealed
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (showLabel) Text(input.label, style = TrefoilType.meta, color = c.muted)
        OutlinedTextField(value, onValue, Modifier.fillMaxWidth().testTag(tag).semantics { contentDescription = input.label; contentDataType = ContentDataType.None }, singleLine = true,
            placeholder = input.placeholder.takeIf { it.isNotEmpty() }?.let { { Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis) } },
            visualTransformation = if (masked) PasswordVisualTransformation() else VisualTransformation.None,
            shape = TfFieldShape, colors = tfFieldColors(),
            // A password keyboard keeps a secret out of the keyboard's learning and suggestions, shown or not.
            keyboardOptions = KeyboardOptions(keyboardType = if (input.secret) KeyboardType.Password else KeyboardType.Text, autoCorrectEnabled = false, imeAction = if (last) ImeAction.Done else ImeAction.Next),
            keyboardActions = KeyboardActions(onDone = { onDone() }),
            trailingIcon = if (input.secret && value.isNotEmpty()) ({
                TextButton(onClick = { revealed = !revealed }, modifier = Modifier.handPointer().semantics { contentDescription = if (revealed) "Hide ${input.label}" else "Show ${input.label}" }) {
                    Text(if (revealed) "Hide" else "Show", style = TrefoilType.meta, color = c.accent)
                }
            }) else null)
    }
}

/** An agent's report for the T3 team: pending, exactly what would be sent, then Send or not; answered, one line that opens it. */
@Composable
internal fun FeedbackRequestCard(request: FeedbackRequest, ui: RequestCardsUi) {
    val c = Tf.colors
    val answer = ui.answers[requestCardKey(request.threadId, request.itemId)]
    val tag = "feedback-request:${request.itemId}"
    when (val display = shown(request.display(), answer, "Sent", "Not sent")) {
        RequestCardDisplay.Pending -> PendingFeedbackRequest(request, ui, answer, tag)
        else -> {
            var open by rememberSaveable(request.itemId) { mutableStateOf(false) }
            Column(Modifier.testTag(tag), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                AnsweredRow("Feedback for the T3 team", display, Modifier.clip(RoundedCornerShape(8.dp)).handPointer().clickable(role = Role.Button) { open = !open }
                    .semantics { stateDescription = if (open) "Expanded" else "Collapsed" }) {
                    Icon(if (open) TfIcons.ChevronUp else TfIcons.ChevronDown, null, Modifier.size(14.dp), tint = c.muted)
                }
                if (open) FeedbackReport(request.preview)
            }
        }
    }
}

@Composable
private fun PendingFeedbackRequest(request: FeedbackRequest, ui: RequestCardsUi, answer: RequestAnswerState?, tag: String) {
    val c = Tf.colors
    val sending = answer as? RequestAnswerState.Sending
    var includeConversation by rememberSaveable(request.itemId) { mutableStateOf(false) }
    CardFrame(tag, "Send this report to the T3 team?") {
        Text("This is everything that leaves your machine. Nothing is sent unless you tap Send.", style = MaterialTheme.typography.bodySmall, color = c.muted)
        request.conversationTrace?.let { trace ->
            val enabled = ui.canAnswer && sending == null
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).handPointer(enabled)
                .toggleable(includeConversation, enabled = enabled, role = Role.Switch, onValueChange = { includeConversation = it }).padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f)) {
                    Text("Include the conversation", style = MaterialTheme.typography.bodyMedium)
                    Text(trace.conversationHint(), style = TrefoilType.meta, color = c.muted)
                }
                Switch(includeConversation, null, enabled = enabled, colors = SwitchDefaults.colors(checkedTrackColor = c.accent, checkedThumbColor = c.onAccent,
                    uncheckedTrackColor = c.s2, uncheckedBorderColor = c.line, uncheckedThumbColor = c.muted))
            }
        }
        FeedbackReport(request.preview(includeConversation))
        if (sending != null) SendingRow(if (sending.answer == RequestAnswer.Accept) "Sending…" else "Closing…")
        else {
            AnswerOutcome(answer, "Your answer may not have reached T3. If this report is still open after reconnecting, answer it again.")
            if (!ui.canAnswer) ui.blockedReason?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = c.muted) }
            else {
                if (!request.complete) Text("This report has parts this version of Trefoil cannot show, so it cannot be sent from here.", style = MaterialTheme.typography.bodySmall, color = c.muted)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HandoffButton("Send", { ui.onAnswerFeedback(request, true, includeConversation) }, enabled = request.complete, primary = true)
                    HandoffButton("Don't send", { ui.onAnswerFeedback(request, false, false) }, enabled = true, primary = false)
                }
            }
        }
    }
}

/** T3 `FeedbackPreview`: the report's fields and, behind a tap, every line of its outline. */
@Composable
private fun FeedbackReport(preview: FeedbackPreview) {
    val c = Tf.colors
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        preview.fields().forEach { (label, value) ->
            Column {
                Text(label, style = TrefoilType.meta, color = c.muted)
                SelectionContainer { Text(value, style = MaterialTheme.typography.bodyMedium, color = c.text) }
            }
        }
        preview.trace?.let { FeedbackOutline(it) }
    }
}

@Composable
private fun FeedbackOutline(trace: FeedbackTrace) {
    val c = Tf.colors
    var open by rememberSaveable { mutableStateOf(false) }
    val mono = TrefoilType.meta.copy(fontFamily = MonoFamily)
    Text("${trace.summary()} · ${if (open) "Hide" else "Show"}", style = TrefoilType.meta, color = c.muted,
        modifier = Modifier.clip(RoundedCornerShape(8.dp)).handPointer().clickable(role = Role.Button) { open = !open }.padding(vertical = 6.dp))
    if (open) trace.lines().forEach { (line, text) ->
        Column {
            Text(line, style = mono, color = c.muted)
            if (text != null) SelectionContainer { Text(text, style = mono, color = c.text) }
        }
    }
}

@Composable
internal fun CardFrame(tag: String, title: String, content: @Composable () -> Unit) {
    val c = Tf.colors
    Surface(Modifier.fillMaxWidth().testTag(tag), shape = RoundedCornerShape(16.dp), color = c.s1, contentColor = c.text, border = BorderStroke(1.dp, c.line)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionLabel("Needs you", dot = c.amber)
            Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            content()
        }
    }
}

@Composable
private fun AnsweredRow(title: String, display: RequestCardDisplay, modifier: Modifier = Modifier, trailing: @Composable () -> Unit = {}) {
    val c = Tf.colors
    val (icon, label) = when (display) {
        RequestCardDisplay.Pending -> return
        is RequestCardDisplay.PendingElsewhere -> TfIcons.Lock to display.label
        is RequestCardDisplay.Answered -> (if (display.accepted) TfIcons.Check else TfIcons.Close) to display.label
    }
    Row(modifier.fillMaxWidth().heightIn(min = 36.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(icon, null, Modifier.size(14.dp), tint = c.muted)
        Text("$title · $label", Modifier.weight(1f), style = TrefoilType.meta, color = c.muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
        trailing()
    }
}

@Composable
internal fun SendingRow(label: String) = Row(Modifier.heightIn(min = 40.dp).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    WorkingSpinner(size = 14.dp)
    Text(label, style = MaterialTheme.typography.bodySmall, color = Tf.colors.muted)
}

/** Why the last answer did not go through, or that its outcome is unknown. */
@Composable
private fun AnswerOutcome(answer: RequestAnswerState?, unknown: String) {
    val c = Tf.colors
    val (text, color) = when (answer) {
        is RequestAnswerState.Failed -> answer.message to c.red
        RequestAnswerState.Unknown -> unknown to c.amber
        else -> return
    }
    Text(text, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall, color = color)
}
