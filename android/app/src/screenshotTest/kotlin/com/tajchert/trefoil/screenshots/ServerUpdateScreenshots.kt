package com.tajchert.trefoil.screenshots

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.ui.Alignment
import com.tajchert.trefoil.ui.ThreadList
import com.tajchert.trefoil.ui.shell.MachineMenuItems
import com.tajchert.trefoil.ui.shell.ShellDestination
import com.tajchert.trefoil.ui.shell.ShellNavModel
import com.tajchert.trefoil.ui.shell.ShellNavigationRail
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.android.tools.screenshot.PreviewTest
import com.tajchert.trefoil.ServerUpdateViewState
import com.tajchert.trefoil.core.model.ServerInstallation
import com.tajchert.trefoil.core.model.ServerMaintenance
import com.tajchert.trefoil.core.model.ServerReleaseCheck
import com.tajchert.trefoil.core.model.ServerSelfUpdateKind
import com.tajchert.trefoil.core.model.ServerUpdateStage
import com.tajchert.trefoil.core.model.ServerUpdateState
import com.tajchert.trefoil.ui.LocalServerUpdate
import com.tajchert.trefoil.ui.MachinesScreen
import com.tajchert.trefoil.ui.ServerUpdateActions
import com.tajchert.trefoil.ui.ServerUpdateCard
import com.tajchert.trefoil.ui.ServerUpdateUi
import com.tajchert.trefoil.ui.Tf

private const val ENV = "env-1"
private val noActions = ServerUpdateActions({}, {}, {}, {})
private val selfUpdating = ServerMaintenance(ENV, "0.37.0", ServerSelfUpdateKind.BootService, false, true, true, null, null, true)
private val available = ServerUpdateState.Checked(ENV, ServerReleaseCheck("0.37.0", "0.38.0", 41))

/** The command is precomputed text: previews never run the model's command builder. */
private const val COMMAND = "npm install --global --prefix '/usr/local' t3@0.38.0"

/** The card on the sheet colour, as the phone's "T3 Code version…" dialog shows it (the dialog is a window, which previews do not capture). */
@Composable
private fun Card(
    update: ServerUpdateState, dark: Boolean = false, maintenance: ServerMaintenance = selfUpdating, reconnectToFinish: Boolean = false,
    live: Boolean = true, command: String? = null, otherMachine: Boolean = false,
) = PinnedTheme(darkTheme = dark) {
    Box(Modifier.fillMaxSize().background(Tf.colors.sheet).padding(20.dp)) {
        ServerUpdateCard("Studio", maintenance, update, reconnectToFinish, live, command, noActions, otherMachine = otherMachine)
    }
}

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 300)
@Composable fun ServerUpdate_Available_Light() = Card(available)

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 300)
@Composable fun ServerUpdate_Available_Dark() = Card(available, dark = true)

/** The server will not install this release itself: its reason replaces the update offer. */
@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 300)
@Composable fun ServerUpdate_Refused_Light() = Card(
    available, maintenance = selfUpdating.copy(refusedUpdates = mapOf("0.38.0" to "0.38.0 needs a newer Node.js than this machine has.")),
)

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 300)
@Composable fun ServerUpdate_UpToDate_Light() = Card(ServerUpdateState.Checked(ENV, ServerReleaseCheck("0.37.0", null)))

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 300)
@Composable fun ServerUpdate_Downloading_Light() = Card(ServerUpdateState.Running(ENV, ServerUpdateStage.Downloading, "0.37.0", "0.38.0"))

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 300)
@Composable fun ServerUpdate_Resuming_Dark() = Card(ServerUpdateState.Running(ENV, ServerUpdateStage.Resuming, "0.37.0", "0.38.0", "upd-1"), dark = true)

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 300)
@Composable fun ServerUpdate_ReconnectToFinish_Light() =
    Card(ServerUpdateState.Running(ENV, ServerUpdateStage.Resuming, "0.37.0", "0.38.0", "upd-1"), reconnectToFinish = true)

/** The restart took the connection: the card stays, with its buttons off but "Stop waiting" available. */
@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 300)
@Composable fun ServerUpdate_ResumingDisconnected_Light() =
    Card(ServerUpdateState.Running(ENV, ServerUpdateStage.Resuming, "0.37.0", "0.38.0", "upd-1"), live = false)

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 340)
@Composable fun ServerUpdate_OtherMachine_Light() =
    Card(ServerUpdateState.Running(ENV, ServerUpdateStage.Resuming, "0.37.0", "0.38.0", "upd-1"), live = false, otherMachine = true)

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 300)
@Composable fun ServerUpdate_Failed_Light() =
    Card(ServerUpdateState.Failed(ENV, "0.37.0", "0.38.0", "The service launcher resumed without committing the requested server version."))

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 300)
@Composable fun ServerUpdate_Succeeded_Dark() = Card(ServerUpdateState.Succeeded(ENV, "0.38.0"), dark = true)

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 300)
@Composable fun ServerUpdate_ManagedOff_Light() = Card(ServerUpdateState.Idle, maintenance = selfUpdating.copy(updatesManagedBy = "Acme Corp"))

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 340)
@Composable fun ServerUpdate_ManualCommand_Light() =
    Card(available, maintenance = selfUpdating.copy(selfUpdate = null, installation = ServerInstallation("npm-global", prefix = "/usr/local")), command = COMMAND)

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 340)
@Composable fun ServerUpdate_ManualCommand_Dark() =
    Card(available, dark = true, maintenance = selfUpdating.copy(selfUpdate = null), command = COMMAND)

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 300)
@Composable fun ServerUpdate_DesktopManaged_Light() = Card(available, maintenance = selfUpdating.copy(selfUpdate = ServerSelfUpdateKind.DesktopManaged))

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 340)
@Composable fun ServerUpdate_Stale_Light() = Card(available, live = false)

/** The tablet inspector of the connected machine, with the card between the summary tiles and the routes. */
@Composable
private fun Inspector(update: ServerUpdateState, dark: Boolean) {
    val state = ScreenshotFixtures.connectedState().copy(environment = ShellFixtures.saved.first(), providers = UsageFixtures.providers)
    val maintenance = selfUpdating.copy(environmentId = state.environment!!.id)
    PinnedTheme(darkTheme = dark) {
        Box(Modifier.fillMaxSize().background(Tf.colors.bg)) {
            CompositionLocalProvider(LocalServerUpdate provides ServerUpdateUi(ServerUpdateViewState(update.withEnvironment(maintenance.environmentId)), maintenance, noActions)) {
                MachinesScreen(state, ShellFixtures.saved, onConnect = {}, onForget = {}, onPair = {}, onSsh = {}, onDisconnect = {}, onBack = null,
                    probes = ShellFixtures.probes, onOpenUsage = {})
            }
        }
    }
}

private fun ServerUpdateState.withEnvironment(id: String): ServerUpdateState = when (this) {
    is ServerUpdateState.Checked -> copy(environmentId = id)
    is ServerUpdateState.Running -> copy(environmentId = id)
    else -> this
}

@PreviewTest @Preview(showBackground = true, widthDp = 1200, heightDp = 900)
@Composable fun ServerUpdate_Inspector_TabletLight() = Inspector(available, dark = false)

@PreviewTest @Preview(showBackground = true, widthDp = 1200, heightDp = 900)
@Composable fun ServerUpdate_Inspector_TabletDark() = Inspector(ServerUpdateState.Running(ENV, ServerUpdateStage.Installing, "0.37.0", "0.38.0"), dark = true)

/** The rail's machine switcher and its menu while the connected machine has an update: the blue dot on the avatar and "Updates available…" first. */
@Composable
private fun RailWithUpdates(dark: Boolean) {
    val state = ScreenshotFixtures.connectedState().copy(environment = ShellFixtures.saved.first())
    val maintenance = selfUpdating.copy(environmentId = state.environment!!.id)
    val model = ShellNavModel(state, ShellFixtures.saved, ShellFixtures.probes, ShellFixtures.noActions, ShellDestination.Threads,
        portBrowserOpen = false, needsYou = 0, onThreads = {}, onNewThread = {}, onSelectMachine = {})
    PinnedTheme(darkTheme = dark) {
        CompositionLocalProvider(LocalServerUpdate provides ServerUpdateUi(ServerUpdateViewState(available.copy(environmentId = maintenance.environmentId)), maintenance, noActions)) {
            Row(Modifier.fillMaxSize().background(Tf.colors.bg)) {
                ShellNavigationRail(model)
                // The menu is a popup, which previews do not capture: its items on the sheet colour, as the popup shows them.
                Surface(Modifier.align(Alignment.Bottom).padding(start = 4.dp, bottom = 64.dp), color = Tf.colors.sheet, shape = RoundedCornerShape(16.dp), shadowElevation = 3.dp, tonalElevation = 3.dp) {
                    Column(Modifier.width(IntrinsicSize.Max).widthIn(min = 112.dp, max = 280.dp).padding(vertical = 8.dp)) { MachineMenuItems(model, onUpdates = {}, close = {}) }
                }
            }
        }
    }
}

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 640)
@Composable fun ServerUpdate_RailDotAndMenu_Light() = RailWithUpdates(dark = false)

/** The phone thread list's machine pill with the dot. */
@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 400)
@Composable fun ServerUpdate_PhonePillDot_Light() {
    val state = ScreenshotFixtures.connectedState().copy(environment = ShellFixtures.saved.first())
    val maintenance = selfUpdating.copy(environmentId = state.environment!!.id)
    PinnedTheme(darkTheme = false) {
        CompositionLocalProvider(LocalServerUpdate provides ServerUpdateUi(ServerUpdateViewState(available.copy(environmentId = maintenance.environmentId)), maintenance, noActions)) {
            ThreadList(state, select = {}, create = {}, shell = ShellFixtures.noActions)
        }
    }
}
