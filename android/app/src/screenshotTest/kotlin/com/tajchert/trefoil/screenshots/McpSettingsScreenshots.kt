package com.tajchert.trefoil.screenshots

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import com.android.tools.screenshot.PreviewTest
import com.tajchert.trefoil.McpSettingsViewState
import com.tajchert.trefoil.McpSwitchKey
import com.tajchert.trefoil.core.model.AgentMcpEntry
import com.tajchert.trefoil.core.model.McpServerEntry
import com.tajchert.trefoil.core.model.McpSettings
import com.tajchert.trefoil.ui.McpSettingsAccess
import com.tajchert.trefoil.ui.McpSettingsActions
import com.tajchert.trefoil.ui.McpSettingsContent
import com.tajchert.trefoil.ui.Tf

private val settings = McpSettings(
    servers = listOf(
        McpServerEntry("linear", true, "https://mcp.linear.app/mcp"),
        McpServerEntry("playwright", false, "npx -y @playwright/mcp@latest --headless"),
    ),
    agentServers = listOf(
        AgentMcpEntry("figma", listOf("claudeAgent"), "https://mcp.figma.com/mcp", off = false, addedToT3 = false),
        AgentMcpEntry("linear", listOf("claudeAgent", "codex"), "https://mcp.linear.app/mcp", off = false, addedToT3 = true),
        AgentMcpEntry("sentry", listOf("codex"), "uvx sentry-mcp", off = true, addedToT3 = false),
    ),
)

private val live = McpSettingsAccess(live = true, canSwitchServers = true, canSwitchAgentServers = true)

@Composable
private fun Screen(view: McpSettingsViewState, access: McpSettingsAccess = live, dark: Boolean = false) {
    PinnedTheme(darkTheme = dark) {
        // The sheet is a window of its own, which previews do not capture; its body is shown on the sheet color.
        Box(Modifier.fillMaxSize().background(Tf.colors.sheet)) {
            McpSettingsContent(view, "Studio", access, McpSettingsActions({}, { _, _ -> }, { _, _ -> }, {}))
        }
    }
}

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 640)
@Composable fun McpSettings_Servers_Light() = Screen(McpSettingsViewState("env", settings))

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 700)
@Composable fun McpSettings_Saving_Dark() = Screen(McpSettingsViewState("env", settings, changing = McpSwitchKey("figma", agent = true)), dark = true)

/** The connection dropped during a change: what was read stays on screen, switches are off and nothing can be refreshed. */
@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 700)
@Composable fun McpSettings_Offline_Light() = Screen(McpSettingsViewState("env", settings,
    changeError = "The change was not confirmed. Check the list before trying again."),
    McpSettingsAccess(live = false, canSwitchServers = false, canSwitchAgentServers = false))
