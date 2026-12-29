/* Wording adapted from T3 Code `ProviderInstanceCard` and `ProviderUpdateLaunchNotification.logic.ts` (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.tajchert.trefoil.AgentRun
import com.tajchert.trefoil.AgentUpdateRow
import com.tajchert.trefoil.ProviderUpdateViewState
import com.tajchert.trefoil.resolveRun
import com.tajchert.trefoil.ui.adaptive.handPointer

/** What the agent card's buttons do. Sending an update only ever follows the confirmation dialog. */
internal class ProviderUpdateActions(
    val onUpdate: (instanceId: String) -> Unit,
    val onUpdateAll: (instanceIds: List<String>) -> Unit,
    val onDismiss: (driver: String) -> Unit,
)

/** The controller's state and actions, for the Machines screen. */
internal data class ProviderUpdateUi(val view: ProviderUpdateViewState, val actions: ProviderUpdateActions)

/** Provided by the app; null (previews, tests) hides the agent update card. */
internal val LocalProviderUpdate = staticCompositionLocalOf<ProviderUpdateUi?> { null }

internal const val AGENT_PERMISSION_TEXT = "This sign-in cannot update agents on this machine."
internal const val AGENT_UNKNOWN_TEXT = "The update may have started. Check the agent's version before trying again."
internal const val AGENT_UPDATED_TEXT = "New sessions will use the updated agent."

private fun agentVersion(value: String?) = value?.let { if (it.startsWith("v")) it else "v$it" }

/** "Codex v0.45.0 → v0.46.0 available", with whichever versions the server reported. */
internal fun agentAvailableText(row: AgentUpdateRow): String {
    val from = agentVersion(row.currentVersion)
    val to = agentVersion(row.latestVersion)
    return when {
        from != null && to != null -> "${row.name} $from → $to available"
        to != null -> "${row.name} $to available"
        else -> "${row.name} update available"
    }
}

/** The names of [rows], upstream `formatProviderList`: "A", "A and B", "A, B, and C". */
internal fun agentNames(rows: List<AgentUpdateRow>): String {
    val names = rows.map { it.name }
    return when {
        names.size <= 1 -> names.joinToString("")
        names.size == 2 -> "${names[0]} and ${names[1]}"
        else -> names.dropLast(1).joinToString(", ") + ", and " + names.last()
    }
}

/** The rows the Machines screen shows for [environmentId], from the connected machine's catalog and this app's own sends. */
internal fun ProviderUpdateUi.rowsFor(environmentId: String, providers: List<com.tajchert.trefoil.core.model.ProviderInstance>): List<AgentUpdateRow> =
    com.tajchert.trefoil.agentUpdateRows(providers, view.runs.takeIf { view.environmentId == environmentId } ?: emptyMap())

/**
 * The card as the Machines screen uses it; empty unless this is the connected machine and an agent has something to show.
 * [live] is a Connected machine with a live shell; [canManage] is the session's `providers:manage`.
 */
@Composable
internal fun AgentUpdatesSection(environmentName: String, rows: List<AgentUpdateRow>, live: Boolean, canManage: Boolean, ui: ProviderUpdateUi, modifier: Modifier = Modifier) {
    if (rows.isEmpty()) return
    AgentUpdatesCard(environmentName, rows, ui.view.runs, ui.view.updatingAll, live, canManage, ui.actions, modifier)
}

/** The "Agents" card: one row per agent with its version, status, the confirmed Update button or the manual command, and "Update all". */
@Composable
internal fun AgentUpdatesCard(
    machine: String, rows: List<AgentUpdateRow>, runs: Map<String, AgentRun>, updatingAll: Boolean, live: Boolean, canManage: Boolean,
    actions: ProviderUpdateActions, modifier: Modifier = Modifier,
) {
    val c = Tf.colors
    val shape = RoundedCornerShape(16.dp)
    var confirming by remember { mutableStateOf<List<String>?>(null) }
    val busy = updatingAll || runs.values.any { it is AgentRun.Sending } || rows.any { it.active }
    val enabled = live && canManage && !busy
    val offerable = rows.filter { it.oneClick }
    Column(modifier.fillMaxWidth().clip(shape).background(c.s1).border(1.dp, c.line, shape).padding(horizontal = 20.dp, vertical = 18.dp).testTag("agent-update-card"),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Agents", Modifier.semantics { heading() }, style = TrefoilType.section, color = c.muted)
        rows.forEachIndexed { index, row ->
            if (index > 0) HorizontalDivider(color = c.line)
            AgentRow(row, resolveRun(runs[row.driver], row), enabled, actions, onUpdate = { confirming = listOf(row.instanceId) })
        }
        if (offerable.size >= 2) OutlinedButton(onClick = { confirming = offerable.map { it.instanceId } }, enabled = enabled, border = BorderStroke(1.dp, c.line),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = c.text), modifier = Modifier.handPointer(enabled).testTag("agent-update-all")) { Text(if (updatingAll) "Updating…" else "Update all") }
        if (!canManage) Text(AGENT_PERMISSION_TEXT, style = TrefoilType.meta, color = c.muted)
        else if (!live && !busy) Text("Offline or out of date. Updates wait for a live connection.", style = TrefoilType.meta, color = c.muted)
    }
    val chosen = confirming?.let { ids -> offerable.filter { it.instanceId in ids } }.orEmpty()
    if (chosen.isNotEmpty()) AgentUpdateConfirmDialog(machine, chosen,
        onConfirm = { confirming = null; if (chosen.size == 1) actions.onUpdate(chosen.single().instanceId) else actions.onUpdateAll(chosen.map { it.instanceId }) }, onDismiss = { confirming = null })
}

@Composable
private fun AgentRow(row: AgentUpdateRow, run: AgentRun?, enabled: Boolean, actions: ProviderUpdateActions, onUpdate: () -> Unit) {
    val c = Tf.colors
    var showOutput by rememberSaveable(row.instanceId) { mutableStateOf(false) }
    // This app's own result wins; otherwise what the server reports for the update.
    val failedMessage = ((run as? AgentRun.Failed)?.message ?: (run as? AgentRun.Unknown)?.let { AGENT_UNKNOWN_TEXT }) ?: if (run == null && (row.updateStatus == "failed" || row.updateStatus == "unchanged")) row.updateMessage ?: "Provider update failed." else null
    Column(Modifier.testTag("agent-row-${row.instanceId}"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(row.name, style = MaterialTheme.typography.bodyLarge, color = c.text)
        val working = run is AgentRun.Sending || row.active
        when {
            working -> {
                val queued = row.updateStatus == "queued" && run !is AgentRun.Sending
                AgentStatus(if (queued) "Waiting to update ${row.name}…" else "Updating ${row.name}…", c.muted, progress = true)
                row.updateMessage?.takeIf { it.isNotBlank() && row.active }?.let { Text(it, style = TrefoilType.meta, color = c.muted) }
            }
            run is AgentRun.Succeeded -> {
                AgentStatus("${row.name} updated. $AGENT_UPDATED_TEXT", c.green)
                TextButton(onClick = { actions.onDismiss(row.driver) }, modifier = Modifier.handPointer()) { Text("Dismiss") }
            }
            failedMessage != null -> {
                AgentStatus(failedMessage, c.red)
                if (run is AgentRun.Failed || run is AgentRun.Unknown) TextButton(onClick = { actions.onDismiss(row.driver) }, modifier = Modifier.handPointer()) { Text("Dismiss") }
            }
            row.behind -> AgentStatus(agentAvailableText(row), c.text)
            row.checkFailed -> AgentStatus("Could not check for updates.", c.muted)
            else -> AgentStatus("${row.name} is up to date.", c.muted)
        }
        row.updateOutput?.takeIf { it.isNotBlank() && !row.active && run !is AgentRun.Sending }?.let { output ->
            TextButton(onClick = { showOutput = !showOutput }, modifier = Modifier.handPointer()) { Text(if (showOutput) "Hide output" else "Show output") }
            if (showOutput) SelectionContainer(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(c.s2).heightIn(max = 220.dp)
                .verticalScroll(rememberScrollState()).padding(12.dp)) { Text(output, style = TrefoilType.mono, color = c.text) }
        }
        if (row.behind && run == null && !row.active) {
            if (row.oneClick) Button(onClick = onUpdate, enabled = enabled, modifier = Modifier.handPointer(enabled),
                colors = ButtonDefaults.buttonColors(containerColor = c.accent, contentColor = c.onAccent)) {
                Text(row.latestVersion?.let { "Update ${row.name} to ${agentVersion(it)}" } ?: "Update ${row.name}")
            }
            row.updateCommand?.let { AgentCommand(it, orManual = row.oneClick) }
        }
    }
}

@Composable
private fun AgentStatus(text: String, color: Color, progress: Boolean = false) {
    val c = Tf.colors
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(text, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = TrefoilType.preview, color = color)
        if (progress) LinearProgressIndicator(Modifier.fillMaxWidth(), color = c.accent, trackColor = c.s2)
    }
}

/** The command to run on that machine, selectable and with a Copy button (upstream "or, update manually using"). */
@Composable
private fun AgentCommand(command: String, orManual: Boolean) {
    val c = Tf.colors
    val clipboard = LocalClipboardManager.current
    Text(if (orManual) "Or update manually using" else "Update manually on this machine using", style = TrefoilType.meta, color = c.muted)
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(c.s2).padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        SelectionContainer(Modifier.weight(1f).padding(vertical = 10.dp)) { Text(command, style = TrefoilType.mono, color = c.text) }
        TextButton(onClick = { clipboard.setText(AnnotatedString(command)) }, modifier = Modifier.handPointer()) { Text("Copy") }
    }
}

/** The confirm step before any agent update is sent. One agent names its version; several are listed. */
@Composable
internal fun AgentUpdateConfirmDialog(machine: String, rows: List<AgentUpdateRow>, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val c = Tf.colors
    val single = rows.singleOrNull()
    AlertDialog(onDismissRequest = onDismiss, containerColor = c.sheet, shape = RoundedCornerShape(28.dp),
        title = { Text(if (single != null) "Update ${single.name}?" else "Update ${rows.size} agents?") },
        text = {
            Text(if (single != null) "Install ${single.name}${agentVersion(single.latestVersion)?.let { " $it" }.orEmpty()} on $machine. $AGENT_UPDATED_TEXT"
            else "Update ${agentNames(rows)} on $machine, one after the other. New sessions will use the updated agents.", color = c.muted)
        },
        confirmButton = { TextButton(onClick = onConfirm) { Text(if (single != null) "Update" else "Update all", color = c.accent) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}
