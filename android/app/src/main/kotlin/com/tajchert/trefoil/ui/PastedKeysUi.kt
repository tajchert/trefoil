/* The pasted key offer adapted from T3 Code mobile `useSecurePastedKeys` and `SecretRequestCard` (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.tajchert.trefoil.core.model.PastedKeyOffer
import com.tajchert.trefoil.core.model.PastedKeyStatus
import com.tajchert.trefoil.core.model.RequestCardDisplay
import com.tajchert.trefoil.core.model.ThreadTarget
import com.tajchert.trefoil.core.model.display
import com.tajchert.trefoil.core.model.inputs

/**
 * Pasted keys as the composer of [target] sees them. Without [canStore] a paste stays plain text, and an [offer] already open
 * cannot be saved and shows [blockedReason]. The callbacks act on [target]; [onTake] says whether it was still the open offer.
 */
@Immutable
class PastedKeysUi(
    val canStore: Boolean = false,
    val blockedReason: String? = null,
    val offer: PastedKeyOffer? = null,
    val target: ThreadTarget? = null,
    val onOffer: (PastedKeyOffer) -> Unit = {},
    val onSave: () -> Unit = {},
    val onTake: (PastedKeyOffer) -> Boolean = { false },
) {
    /** For the conversation showing [threadId]: nothing when this belongs elsewhere, and nothing is stored until its rows are [fresh]. */
    internal fun forConversation(environmentId: String?, threadId: String?, fresh: Boolean): PastedKeysUi = when {
        target != null && (target.environmentId != environmentId || target.threadId != threadId) -> PastedKeysUi()
        fresh || !canStore -> this
        else -> PastedKeysUi(blockedReason = "Catching up with this thread…", offer = offer, target = target, onTake = onTake)
    }
}

val LocalPastedKeys = staticCompositionLocalOf { PastedKeysUi() }

/**
 * T3 `fillPendingSecretRequest`: the newest pending request of [threadId] with an empty secret field takes the key, and its row
 * is returned. Null when there is none among the [shown] rows: a key must not go into a card the user cannot see, so one behind
 * "Load earlier turns" or folded into completed work does not count.
 */
internal fun fillPendingSecretRequest(shown: List<ConversationEntry>, threadId: String?, ui: RequestCardsUi, drafts: SecretDrafts, value: String): ConversationEntry? {
    if (!ui.canAnswer) return null
    for (entry in shown.asReversed()) {
        val request = (entry as? ConversationEntry.Activities)?.activities?.singleOrNull()?.secretRequest ?: continue
        if (request.threadId != threadId || request.display() != RequestCardDisplay.Pending) continue
        when (ui.answers[requestCardKey(request.threadId, request.itemId)]) { is RequestAnswerState.Sending, is RequestAnswerState.Accepted -> continue; else -> Unit }
        val input = request.inputs().firstOrNull { it.secret && drafts[request.itemId, it.key].isEmpty() } ?: continue
        drafts[request.itemId, input.key] = value
        return entry
    }
    return null
}

/** Above the composer after a paste with keys in it: save them privately, keep the paste as text, or drop them. Shows names, never a key. */
@Composable
internal fun PastedKeyCard(offer: PastedKeyOffer, ui: PastedKeysUi, onSave: () -> Unit, onKeepText: () -> Unit, onRemove: () -> Unit, modifier: Modifier = Modifier) {
    val c = Tf.colors
    val one = offer.secrets.size == 1
    val names = offer.secrets.joinToString(", ") { it.name }
    val small = MaterialTheme.typography.bodySmall
    Box(modifier) {
        CardFrame("pasted-key-card", if (one) "Save this key privately?" else "Save these keys privately?") {
            Text(if (one) "$names looks like an API key. Save it to a private file and the chat shows only its name. The agent's commands can read it for 24 hours."
                else "$names look like API keys. Save them to private files and the chat shows only their names. The agent's commands can read them for 24 hours.",
                Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = small, color = c.muted)
            val status = offer.status
            if (status == PastedKeyStatus.Saving || status == PastedKeyStatus.Saved) SendingRow("Saving…")
            else {
                if (status is PastedKeyStatus.Failed) Text(status.message, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = small, color = c.red)
                if (status == PastedKeyStatus.Unknown) Text("T3 may not have saved ${if (one) "the key" else "every key"}. Save again, paste as text, or remove.",
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = small, color = c.amber)
                if (!ui.canStore) ui.blockedReason?.let { Text(it, style = small, color = c.muted) }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HandoffButton("Save privately", onSave, enabled = ui.canStore, primary = true)
                    HandoffButton("Paste as text", onKeepText, enabled = true, primary = false)
                    HandoffButton("Remove", onRemove, enabled = true, primary = false)
                }
            }
        }
    }
}
