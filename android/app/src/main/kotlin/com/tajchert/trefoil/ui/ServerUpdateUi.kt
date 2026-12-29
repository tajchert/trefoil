/* Wording adapted from T3 Code mobile `SettingsEnvironmentDetailRouteScreen` and `OutdatedServerUpdateSection` (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.tajchert.trefoil.AgentUpdateRow
import com.tajchert.trefoil.ServerUpdateViewState
import com.tajchert.trefoil.core.model.ClientState
import com.tajchert.trefoil.core.model.ConnectionStatus
import com.tajchert.trefoil.core.model.SavedEnvironment
import com.tajchert.trefoil.core.model.ServerMaintenance
import com.tajchert.trefoil.core.model.ServerSelfUpdateKind
import com.tajchert.trefoil.core.model.ServerUpdateStage
import com.tajchert.trefoil.core.model.ServerUpdateState
import com.tajchert.trefoil.core.model.manualServerUpdateCommand
import com.tajchert.trefoil.environmentIdOrNull
import com.tajchert.trefoil.ui.adaptive.TfAdaptiveSheet
import com.tajchert.trefoil.ui.adaptive.TfIconButton
import com.tajchert.trefoil.ui.adaptive.handPointer

/** What the card's buttons do. Sending an update only ever follows the confirmation dialog. */
internal class ServerUpdateActions(
    val onCheck: () -> Unit,
    val onUpdate: () -> Unit,
    val onDismiss: () -> Unit,
    val onReconnect: () -> Unit,
)

/** The controller's state and the connected server's capabilities, for the Machines screen. */
internal data class ServerUpdateUi(val view: ServerUpdateViewState, val maintenance: ServerMaintenance?, val actions: ServerUpdateActions)

/** Provided by the app; null (previews, tests) hides every "T3 Code" version entry. */
internal val LocalServerUpdate = staticCompositionLocalOf<ServerUpdateUi?> { null }

internal const val DESKTOP_UPDATE_TEXT = "Update the desktop app on this machine."
internal const val MANUAL_UPDATE_TEXT = "Update and restart T3 Code on this machine."

internal fun managedUpdatesText(organization: String) = "$organization manages T3 Code updates."

internal fun serverUpdateStageText(stage: ServerUpdateStage): String = when (stage) {
    ServerUpdateStage.Downloading -> "Downloading update…"
    ServerUpdateStage.Installing -> "Installing update…"
    ServerUpdateStage.Resuming -> "Restarting and reconnecting…"
}

/**
 * The card as the Machines screen uses it: picks the state that belongs to [environment], computes the manual command
 * and is empty unless this machine is the connected one with its capabilities read.
 */
@Composable
internal fun ServerUpdateSection(environment: SavedEnvironment, live: Boolean, ui: ServerUpdateUi, modifier: Modifier = Modifier) {
    val maintenance = ui.maintenance?.takeIf { it.environmentId == environment.id } ?: return
    val update = ui.view.update.takeIf { it.environmentIdOrNull() == environment.id } ?: ServerUpdateState.Idle
    val target = (update as? ServerUpdateState.Checked)?.check?.targetVersion
    val command = if (target != null && target !in maintenance.refusedUpdates && !maintenance.canSelfUpdate && maintenance.updatesManagedBy == null && maintenance.selfUpdate != ServerSelfUpdateKind.DesktopManaged)
        remember(target, maintenance.installation) { manualServerUpdateCommand(target, maintenance.installation) } else null
    ServerUpdateCard(environment.name, maintenance, update, ui.view.reconnectToFinish, live, command, ui.actions, modifier, otherMachine = ui.view.otherMachine)
}

/** The "T3 Code" card: version, check, and (when the server may update itself) the confirmed update. */
@Composable
internal fun ServerUpdateCard(
    machine: String, maintenance: ServerMaintenance, update: ServerUpdateState, reconnectToFinish: Boolean, live: Boolean,
    manualCommand: String?, actions: ServerUpdateActions, modifier: Modifier = Modifier, otherMachine: Boolean = false,
) {
    val c = Tf.colors
    val shape = RoundedCornerShape(16.dp)
    var confirming by rememberSaveable { mutableStateOf(false) }
    val running = update is ServerUpdateState.Running
    val busy = running || update is ServerUpdateState.Checking
    val managed = maintenance.updatesManagedBy
    Column(modifier.fillMaxWidth().clip(shape).background(c.s1).border(1.dp, c.line, shape).padding(horizontal = 20.dp, vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("T3 Code", Modifier.semantics { heading() }, style = TrefoilType.section, color = c.muted)
        Text("Version ${maintenance.serverVersion}", style = MaterialTheme.typography.bodyLarge, color = c.text)
        if (managed != null) {
            Text(managedUpdatesText(managed), style = TrefoilType.preview, color = c.muted)
            return@Column
        }
        when (update) {
            ServerUpdateState.Idle -> Unit
            is ServerUpdateState.Checking -> StatusLine("Checking for updates…", c.muted, progress = true)
            is ServerUpdateState.Checked -> {
                val target = update.check.targetVersion
                if (target == null) StatusLine("You are up to date.", c.muted)
                else StatusLine("Version $target is available.", c.text)
            }
            is ServerUpdateState.Running -> {
                StatusLine(serverUpdateStageText(update.stage), c.muted, progress = true)
                if (update.stage == ServerUpdateStage.Resuming) {
                    if (otherMachine) StatusLine("Another machine is selected. Switch back to $machine to finish the update.", c.amber)
                    else if (reconnectToFinish) StatusLine("Reconnect to finish the update.", c.amber)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (reconnectToFinish && !otherMachine) OutlinedButton(onClick = actions.onReconnect, border = BorderStroke(1.dp, c.line),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = c.text), modifier = Modifier.handPointer()) { Text("Reconnect") }
                        // Stops watching only; the server keeps going and nothing is sent.
                        TextButton(onClick = actions.onDismiss, modifier = Modifier.handPointer()) { Text("Stop waiting") }
                    }
                }
            }
            is ServerUpdateState.Failed -> StatusLine(update.message, c.red)
            is ServerUpdateState.Succeeded -> StatusLine("Updated to ${update.targetVersion}.", c.green)
        }
        val target = (update as? ServerUpdateState.Checked)?.check?.targetVersion
        val refusal = target?.let { maintenance.refusedUpdates[it] }
        if (target != null) when {
            // The server will not install this release until it restarts: say why instead of offering it.
            refusal != null -> StatusLine(refusal, c.red)
            maintenance.canSelfUpdate -> Button(onClick = { confirming = true }, enabled = live, modifier = Modifier.handPointer(live),
                colors = ButtonDefaults.buttonColors(containerColor = c.accent, contentColor = c.onAccent)) { Text("Update to $target") }
            maintenance.selfUpdate == ServerSelfUpdateKind.DesktopManaged -> Text(DESKTOP_UPDATE_TEXT, style = TrefoilType.preview, color = c.muted)
            else -> ManualUpdate(manualCommand)
        }
        if (!busy) {
            val label = when (update) {
                is ServerUpdateState.Failed -> "Check again"
                else -> "Check for updates"
            }
            OutlinedButton(onClick = actions.onCheck, enabled = live, border = BorderStroke(1.dp, c.line),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = c.text), modifier = Modifier.handPointer(live)) { Text(label) }
        }
        if (!live && !busy) Text("Offline or out of date. Updates wait for a live connection.", style = TrefoilType.meta, color = c.muted)
    }
    if (confirming && checkedTarget(update) != null && checkedTarget(update) !in maintenance.refusedUpdates) ServerUpdateConfirmDialog(machine, checkedTarget(update)!!,
        onConfirm = { confirming = false; actions.onUpdate() }, onDismiss = { confirming = false })
}

private fun checkedTarget(update: ServerUpdateState): String? = (update as? ServerUpdateState.Checked)?.check?.targetVersion

@Composable
private fun StatusLine(text: String, color: androidx.compose.ui.graphics.Color, progress: Boolean = false) {
    val c = Tf.colors
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(text, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = TrefoilType.preview, color = color)
        if (progress) LinearProgressIndicator(Modifier.fillMaxWidth(), color = c.accent, trackColor = c.s2)
    }
}

/** The server cannot update itself: the command to run on that machine, selectable and with a Copy button. */
@Composable
private fun ManualUpdate(command: String?) {
    val c = Tf.colors
    val clipboard = LocalClipboardManager.current
    Text(MANUAL_UPDATE_TEXT, style = TrefoilType.preview, color = c.muted)
    if (command == null) return
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(c.s2).padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        SelectionContainer(Modifier.weight(1f).padding(vertical = 10.dp)) { Text(command, style = TrefoilType.mono, color = c.text) }
        TextButton(onClick = { clipboard.setText(AnnotatedString(command)) }, modifier = Modifier.handPointer()) { Text("Copy") }
    }
}

/** Upstream's confirm alert. The server restarts, so this is always an explicit second step. */
@Composable
internal fun ServerUpdateConfirmDialog(machine: String, version: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val c = Tf.colors
    AlertDialog(onDismissRequest = onDismiss, containerColor = c.sheet, shape = RoundedCornerShape(28.dp),
        title = { Text("Update $machine?") },
        text = { Text("Install T3 Code $version. The server will restart and reconnect. Running threads may be interrupted.", color = c.muted) },
        confirmButton = { TextButton(onClick = onConfirm) { Text("Update", color = c.accent) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}

/** The cards as a sheet (a dialog on wide windows), for the phone's machine menu: the T3 Code card ([ui]) and the agents card ([agents]). */
@Composable
internal fun ServerUpdateDialog(
    environment: SavedEnvironment, live: Boolean, ui: ServerUpdateUi?, agents: ProviderUpdateUi?, agentRows: List<AgentUpdateRow>, canManageAgents: Boolean, onClose: () -> Unit,
) {
    TfAdaptiveSheet(onClose, dialogMaxWidth = 520.dp) {
        Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, bottom = 20.dp)) {
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(if (agents != null) "Updates on ${environment.name}" else "T3 Code on ${environment.name}", style = MaterialTheme.typography.titleLarge, color = Tf.colors.text,
                    modifier = Modifier.weight(1f).semantics { heading() })
                TfIconButton(TfIcons.Close, "Close", onClose, Modifier.size(48.dp), tint = Tf.colors.text)
            }
            Column(Modifier.padding(end = 8.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (ui != null) ServerUpdateSection(environment, live, ui)
                if (agents != null) AgentUpdatesSection(environment.name, agentRows, live, canManageAgents, agents)
            }
        }
    }
}

/** The machine menu's entry; only for a current, connected machine whose capabilities are read or that has agents to update. */
@Composable
internal fun ServerUpdateMenuItem(agents: Boolean = false, open: () -> Unit) {
    DropdownMenuItem(text = { Text(if (agents) "Updates…" else "T3 Code version…") }, leadingIcon = { Icon(TfIcons.Refresh, null, Modifier.size(20.dp)) }, onClick = open)
}

/** The card or menu entry shows for [environmentId]: its capabilities are read, or kept through a running update's restart. */
internal fun ServerUpdateUi.appliesTo(environmentId: String): Boolean = maintenance?.environmentId == environmentId

/**
 * How many things can be updated on [environmentId], for the dot on the current machine: T3 Code when a check found a target version and updates
 * are not managed by someone else, plus each agent row that is behind. Zero unless the machine is the connected one.
 */
internal fun updatesAvailableCount(environmentId: String?, connected: Boolean, server: ServerUpdateUi?, agentRows: List<AgentUpdateRow>): Int {
    if (environmentId == null || !connected) return 0
    val checked = server?.view?.update as? ServerUpdateState.Checked
    val serverUpdate = checked != null && checked.environmentId == environmentId && checked.check.targetVersion != null &&
        server.maintenance?.environmentId == environmentId && server.maintenance.updatesManagedBy == null &&
        checked.check.targetVersion !in server.maintenance.refusedUpdates
    return (if (serverUpdate) 1 else 0) + agentRows.count { it.behind }
}

/** [updatesAvailableCount] for the connected machine in [state], read from the app's update controllers. */
@Composable
internal fun currentMachineUpdateCount(state: ClientState): Int {
    val server = LocalServerUpdate.current
    val agents = LocalProviderUpdate.current
    val id = state.environment?.id
    val connected = state.connection == ConnectionStatus.Connected
    val rows = if (id != null && connected) agents?.rowsFor(id, state.providers).orEmpty() else emptyList()
    return updatesAvailableCount(id, connected, server, rows)
}

/** The blue badge dot of "updates available", ringed with [ring] (the surface behind it) so it reads on top of an avatar or pill. */
@Composable
internal fun UpdateDot(ring: androidx.compose.ui.graphics.Color, modifier: Modifier = Modifier, size: androidx.compose.ui.unit.Dp = 10.dp) {
    Box(modifier.size(size + 4.dp).background(ring, androidx.compose.foundation.shape.CircleShape).padding(2.dp).background(Tf.colors.blue, androidx.compose.foundation.shape.CircleShape))
}

/** The sheet behind "Updates available…": the update cards of the current machine, with the arguments the Machines card passes. */
@Composable
internal fun CurrentMachineUpdateDialog(state: ClientState, onClose: () -> Unit) {
    val environment = state.environment
    val server = environment?.let { env -> LocalServerUpdate.current?.takeIf { it.appliesTo(env.id) } }
    val agents = LocalProviderUpdate.current
    val rows = if (environment != null) agents?.rowsFor(environment.id, state.providers).orEmpty() else emptyList()
    // Nothing to show (disconnected, capabilities gone): tell the host to forget it was open, so it does not pop up again on reconnect.
    if (environment == null || (server == null && rows.isEmpty())) { LaunchedEffect(Unit) { onClose() }; return }
    ServerUpdateDialog(environment, state.connection == ConnectionStatus.Connected && state.shellLive, server, agents?.takeIf { rows.isNotEmpty() }, rows, state.canManageProviders, onClose)
}
