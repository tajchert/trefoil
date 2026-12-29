package com.tajchert.trefoil.screenshots

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.android.tools.screenshot.PreviewTest
import com.tajchert.trefoil.AgentRun
import com.tajchert.trefoil.AgentUpdateRow
import com.tajchert.trefoil.ProviderUpdateViewState
import com.tajchert.trefoil.core.model.ProviderInstance
import com.tajchert.trefoil.core.model.ProviderUpdateState
import com.tajchert.trefoil.core.model.ProviderVersionAdvisory
import com.tajchert.trefoil.agentUpdateRows
import com.tajchert.trefoil.ui.AgentUpdatesCard
import com.tajchert.trefoil.ui.LocalProviderUpdate
import com.tajchert.trefoil.ui.MachinesScreen
import com.tajchert.trefoil.ui.ProviderUpdateActions
import com.tajchert.trefoil.ui.ProviderUpdateUi
import com.tajchert.trefoil.ui.Tf

private val noActions = ProviderUpdateActions({}, { _ -> }, {})

private fun advisory(canUpdate: Boolean, current: String, latest: String, command: String? = null) =
    ProviderVersionAdvisory("behind_latest", current, latest, command, canUpdate)

private val codexBehind = ProviderInstance("codex", "codex", "Codex", versionAdvisory = advisory(true, "0.45.0", "0.46.1", "npm install -g @openai/codex@latest"))
private val claudeBehind = ProviderInstance("claude", "claudeAgent", "Claude", versionAdvisory = advisory(true, "2.1.4", "2.1.9", "claude update"))
private val codexManual = codexBehind.copy(versionAdvisory = advisory(false, "0.45.0", "0.46.1", "npm install -g @openai/codex@latest"))

/** The card on the sheet colour, as the phone's "Updates…" dialog shows it (the dialog is a window, which previews do not capture). */
@Composable
private fun Card(
    providers: List<ProviderInstance>, dark: Boolean = false, runs: Map<String, AgentRun> = emptyMap(), live: Boolean = true, canManage: Boolean = true,
) = PinnedTheme(darkTheme = dark) {
    Box(Modifier.fillMaxSize().background(Tf.colors.sheet).padding(20.dp)) {
        AgentUpdatesCard("Studio", agentUpdateRows(providers, runs), runs, updatingAll = false, live = live, canManage = canManage, actions = noActions)
    }
}

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 360)
@Composable fun AgentUpdate_BehindWithUpdate_Light() = Card(listOf(codexBehind))

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 360)
@Composable fun AgentUpdate_BehindWithUpdate_Dark() = Card(listOf(codexBehind), dark = true)

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 640)
@Composable fun AgentUpdate_UpdateAll_Light() = Card(listOf(codexBehind, claudeBehind))

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 640)
@Composable fun AgentUpdate_UpdateAll_Dark() = Card(listOf(codexBehind, claudeBehind), dark = true)

/** The server could not look up Claude's newest version: it is named instead of being left out as up to date. */
@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 640)
@Composable fun AgentUpdate_CheckFailed_Light() = Card(
    listOf(codexBehind, claudeBehind.copy(versionAdvisory = ProviderVersionAdvisory("unknown", "2.1.4", null, null, true, checkFailed = true))),
)

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 300)
@Composable fun AgentUpdate_ManualCommand_Light() = Card(listOf(codexManual))

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 300)
@Composable fun AgentUpdate_ManualCommand_Dark() = Card(listOf(codexManual), dark = true)

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 300)
@Composable fun AgentUpdate_Running_Light() = Card(listOf(codexBehind.copy(updateState = ProviderUpdateState("running", message = "Installing 0.46.1…"))))

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 300)
@Composable fun AgentUpdate_Queued_Dark() = Card(listOf(codexBehind.copy(updateState = ProviderUpdateState("queued")), claudeBehind.copy(updateState = ProviderUpdateState("running"))), dark = true)

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 420)
@Composable fun AgentUpdate_Failed_Light() =
    Card(listOf(codexBehind), runs = mapOf("codex" to AgentRun.Failed("EACCES: permission denied, rename '/usr/local/lib/node_modules/@openai/codex'")))

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 420)
@Composable fun AgentUpdate_Failed_Dark() =
    Card(listOf(codexBehind.copy(updateState = ProviderUpdateState("failed", message = "npm exited with code 243."))), dark = true)

/** Already on the latest version after this app's update: the result stays until dismissed. */
@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 300)
@Composable fun AgentUpdate_UpToDate_Light() =
    Card(listOf(codexBehind.copy(versionAdvisory = ProviderVersionAdvisory("current", "0.46.1", "0.46.1", null, true))), runs = mapOf("codex" to AgentRun.Succeeded))

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 300)
@Composable fun AgentUpdate_UpToDate_Dark() =
    Card(listOf(codexBehind.copy(versionAdvisory = ProviderVersionAdvisory("current", "0.46.1", "0.46.1", null, true))), dark = true, runs = mapOf("codex" to AgentRun.Succeeded))

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 360)
@Composable fun AgentUpdate_Stale_Light() = Card(listOf(codexBehind), live = false)

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 400)
@Composable fun AgentUpdate_NoPermission_Light() = Card(listOf(codexBehind), canManage = false)

/** The tablet inspector of the connected machine, with the agents card under the T3 Code position and above the routes. */
@Composable
private fun Inspector(providers: List<ProviderInstance>, dark: Boolean) {
    val state = ScreenshotFixtures.connectedState().copy(environment = ShellFixtures.saved.first(), providers = providers, canManageProviders = true)
    PinnedTheme(darkTheme = dark) {
        Box(Modifier.fillMaxSize().background(Tf.colors.bg)) {
            CompositionLocalProvider(LocalProviderUpdate provides ProviderUpdateUi(ProviderUpdateViewState(), noActions)) {
                MachinesScreen(state, ShellFixtures.saved, onConnect = {}, onForget = {}, onPair = {}, onSsh = {}, onDisconnect = {}, onBack = null,
                    probes = ShellFixtures.probes, onOpenUsage = {})
            }
        }
    }
}

@PreviewTest @Preview(showBackground = true, widthDp = 1200, heightDp = 900)
@Composable fun AgentUpdate_Inspector_TabletLight() = Inspector(listOf(codexBehind, claudeBehind), dark = false)

@PreviewTest @Preview(showBackground = true, widthDp = 1200, heightDp = 900)
@Composable fun AgentUpdate_Inspector_TabletDark() =
    Inspector(listOf(codexBehind.copy(updateState = ProviderUpdateState("running")), claudeBehind), dark = true)
