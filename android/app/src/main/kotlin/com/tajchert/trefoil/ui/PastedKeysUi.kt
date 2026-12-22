/* The pasted key offer adapted from T3 Code mobile `useSecurePastedKeys` and `SecretRequestCard` (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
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
import com.tajchert.trefoil.core.model.ToolActivity
import com.tajchert.trefoil.core.model.display
import com.tajchert.trefoil.core.model.inputs

/**
 * Pasted keys as the composer sees them. Without [canStore] a paste stays plain text, and an offer already open cannot be saved
 * and shows [blockedReason]. [offers] are by thread id; [onTake] removes one and says whether it was still the open one.
 */
@Immutable
class PastedKeysUi(
    val canStore: Boolean = false,
    val blockedReason: String? = null,
    val offers: Map<String, PastedKeyOffer> = emptyMap(),
    val onOffer: (threadId: String, PastedKeyOffer) -> Unit = { _, _ -> },
    val onSave: (threadId: String) -> Unit = {},
    val onTake: (threadId: String, PastedKeyOffer) -> Boolean = { _, _ -> false },
)

val LocalPastedKeys = staticCompositionLocalOf { PastedKeysUi() }

/** T3 `fillPendingSecretRequest`: the newest pending request with an empty secret field takes the key. False when there is none. */
internal fun fillPendingSecretRequest(activities: List<ToolActivity>, ui: RequestCardsUi, drafts: SecretDrafts, value: String): Boolean {
    if (!ui.canAnswer) return false
    for (request in activities.asReversed().mapNotNull { it.secretRequest }) {
        if (request.display() != RequestCardDisplay.Pending) continue
        when (ui.answers[requestCardKey(request.threadId, request.itemId)]) { is RequestAnswerState.Sending, is RequestAnswerState.Accepted -> continue; else -> Unit }
        val input = request.inputs().firstOrNull { it.secret && drafts[request.itemId, it.key].isBlank() } ?: continue
        drafts[request.itemId, input.key] = value
        return true
    }
    return false
}

/** Above the composer after a paste with keys in it: save them privately, or keep the paste as text. Shows names, never a key. */
@Composable
internal fun PastedKeyCard(offer: PastedKeyOffer, ui: PastedKeysUi, onSave: () -> Unit, onKeepText: () -> Unit, modifier: Modifier = Modifier) {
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
                if (status == PastedKeyStatus.Unknown) Text("T3 may not have saved ${if (one) "the key" else "every key"}. Save again, or paste as text.",
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = small, color = c.amber)
                if (!ui.canStore) ui.blockedReason?.let { Text(it, style = small, color = c.muted) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HandoffButton("Save privately", onSave, enabled = ui.canStore, primary = true)
                    HandoffButton("Paste as text", onKeepText, enabled = true, primary = false)
                }
            }
        }
    }
}
