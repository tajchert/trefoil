package com.tajchert.trefoil.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tajchert.trefoil.McpSettingsViewState
import com.tajchert.trefoil.McpSwitchKey
import com.tajchert.trefoil.core.model.ClientState
import com.tajchert.trefoil.ui.adaptive.TfAdaptiveSheet
import com.tajchert.trefoil.ui.adaptive.TfIconButton
import com.tajchert.trefoil.ui.adaptive.handPointer

/** Opens the MCP servers screen; null (previews, screenshots) hides the menu entry. */
internal val LocalMcpSettings = staticCompositionLocalOf<(() -> Unit)?> { null }

/** What the current connection and grants allow. Switches are off whenever the machine's state is not live. */
data class McpSettingsAccess(val live: Boolean, val canSwitchServers: Boolean, val canSwitchAgentServers: Boolean)

internal fun mcpSettingsAccess(state: ClientState): McpSettingsAccess =
    McpSettingsAccess(state.shellLive, state.shellLive && state.canManageProviders, state.shellLive && state.canWriteSettings)

internal class McpSettingsActions(
    val onRefresh: () -> Unit,
    val onServer: (name: String, on: Boolean) -> Unit,
    val onAgentServer: (name: String, on: Boolean) -> Unit,
    val onClose: () -> Unit,
)

/** The app menu's entry; disabled until the machine's state is live. */
@Composable
internal fun McpSettingsMenuItem(state: ClientState, close: () -> Unit) {
    val open = LocalMcpSettings.current ?: return
    if (state.environment == null) return
    DropdownMenuItem(text = { Text("MCP servers…") }, enabled = state.shellLive,
        leadingIcon = { Icon(TfIcons.Wrench, null, Modifier.size(20.dp)) }, onClick = { close(); open() })
}

/** The MCP servers screen as a sheet (dialog on wide windows). */
@Composable
internal fun McpSettingsSheet(view: McpSettingsViewState, machine: String, access: McpSettingsAccess, actions: McpSettingsActions) {
    TfAdaptiveSheet(actions.onClose, dialogMaxWidth = 520.dp) {
        McpSettingsContent(view, machine, access, actions, Modifier.verticalScroll(rememberScrollState()))
    }
}

/** T3 Code's own MCP servers, then the ones the agents on [machine] configure themselves. */
@Composable
internal fun McpSettingsContent(view: McpSettingsViewState, machine: String, access: McpSettingsAccess, actions: McpSettingsActions, modifier: Modifier = Modifier) {
    val c = Tf.colors
    val settings = view.settings
    Column(modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, bottom = 20.dp)) {
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("MCP servers", style = MaterialTheme.typography.headlineSmall, color = c.text, modifier = Modifier.weight(1f).semantics { heading() })
            val canRefresh = access.live && !view.loading
            TfIconButton(TfIcons.Refresh, "Refresh", actions.onRefresh, Modifier.size(48.dp), enabled = canRefresh, tint = if (canRefresh) c.text else c.muted.copy(alpha = .5f))
            TfIconButton(TfIcons.Close, "Close", actions.onClose, Modifier.size(48.dp), tint = c.text)
        }
        Column(Modifier.padding(end = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Tools the agents on $machine can call.", style = TrefoilType.preview, color = c.muted)
            if (view.loading || view.changing != null) LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 8.dp), color = c.accent, trackColor = c.s2)
            if (!access.live) McpNote("Offline or out of date. Changes wait for a live connection.")
            view.changeError?.let { McpError(it) }
            view.loadError?.let {
                McpError(it)
                TextButton(onClick = actions.onRefresh, enabled = access.live && !view.loading, modifier = Modifier.handPointer()) { Text("Try again") }
            }
            if (settings == null) return@Column

            SectionLabel("T3 Code", Modifier.padding(top = 12.dp))
            if (settings.servers.isEmpty()) McpNote("No MCP servers configured in T3 Code.")
            settings.servers.forEach { server ->
                McpRow(server.name, listOf(server.summary), server.enabled, access.canSwitchServers && view.changing == null,
                    view.changing == McpSwitchKey(server.name, agent = false)) { actions.onServer(server.name, it) }
            }
            if (settings.servers.isNotEmpty() && access.live && !access.canSwitchServers) McpNote("This connection may not change T3 Code's servers.")

            SectionLabel("From your agents", Modifier.padding(top = 12.dp))
            val agents = settings.agentServers
            when {
                settings.agentServersError != null -> McpError(settings.agentServersError!!)
                agents == null -> McpNote("This connection may not read the agents' own servers.")
                agents.isEmpty() -> McpNote("No agent configures a server of its own.")
                else -> {
                    McpNote("Turning one off keeps every agent in T3 Code from loading it. Their config files stay as they are.")
                    agents.forEach { server ->
                        val detail = listOfNotNull(
                            server.agents.joinToString { if (it == "claudeAgent") "Claude" else usageProviderLabel(it) }.takeIf { it.isNotEmpty() },
                            if (server.addedToT3) "Added to T3 Code, switch it above" else server.summary,
                        )
                        McpRow(server.name, detail, !server.off, access.canSwitchAgentServers && !server.addedToT3 && view.changing == null,
                            view.changing == McpSwitchKey(server.name, agent = true)) { actions.onAgentServer(server.name, it) }
                    }
                }
            }
        }
    }
}

@Composable
private fun McpRow(name: String, detail: List<String>, on: Boolean, enabled: Boolean, changing: Boolean, onChange: (Boolean) -> Unit) {
    val c = Tf.colors
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).toggleable(on, enabled = enabled, role = Role.Switch, onValueChange = onChange).handPointer(enabled).padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.bodyLarge, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            detail.forEach { Text(it, style = TrefoilType.meta, color = c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            if (changing) Text("Saving…", style = TrefoilType.meta, color = c.accent)
        }
        Switch(checked = on, onCheckedChange = null, enabled = enabled, colors = SwitchDefaults.colors(
            checkedTrackColor = c.accent, checkedThumbColor = c.onAccent, uncheckedTrackColor = c.s2, uncheckedBorderColor = c.line, uncheckedThumbColor = c.muted))
    }
}

@Composable
private fun McpNote(text: String) = Text(text, style = TrefoilType.meta, color = Tf.colors.muted, modifier = Modifier.padding(vertical = 4.dp))

@Composable
private fun McpError(text: String) =
    Text(text, style = TrefoilType.preview, color = Tf.colors.red, modifier = Modifier.padding(vertical = 4.dp).semantics { liveRegion = LiveRegionMode.Polite })
