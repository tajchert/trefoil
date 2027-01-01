/* "Stop turn and send" for a queued skill adapted from T3 Code `queuedSkillRestart` (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.tajchert.trefoil.core.model.ClientState
import com.tajchert.trefoil.core.model.QueuedSkillRestart

/** The offer the server's refusal of "Send now" left open, and the user's answer to it. */
data class QueuedSkillRestartUi(val restart: QueuedSkillRestart? = null, val onConfirm: () -> Unit = {}, val onDismiss: () -> Unit = {})

/** The offer holds only while [state] still shows that thread, the queued message and the run attempt it would stop. */
internal fun QueuedSkillRestart.stillApplies(state: ClientState): Boolean =
    state.environment?.id == environmentId && state.selectedThreadId == threadId && state.activeRunId == targetRunId &&
        state.queuedMessages.any { it.runId == runId } && state.runs.any { it.id == targetRunId && it.activeAttemptId == attemptId }

val LocalQueuedSkillRestart = staticCompositionLocalOf { QueuedSkillRestartUi() }

/** [enabled] is false while disconnected, stale or while a queue command is in flight; keeping it queued always works. */
@Composable
internal fun QueuedSkillRestartContent(enabled: Boolean, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val c = Tf.colors
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp).testTag("queued-skill-restart"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Skill cannot be steered without a new turn", style = MaterialTheme.typography.titleMedium)
        Text("This provider doesn't allow sending skills in a steer.", style = MaterialTheme.typography.bodyMedium, color = c.muted)
        Row(Modifier.align(Alignment.End), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = onDismiss) { Text("Keep queued") }
            Button(onClick = onConfirm, enabled = enabled, colors = ButtonDefaults.buttonColors(containerColor = c.accent, contentColor = c.onAccent)) { Text("Stop turn and send") }
        }
    }
}
