package com.tajchert.trefoil.screenshots

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.android.tools.screenshot.PreviewTest
import com.tajchert.trefoil.core.model.ClientState
import com.tajchert.trefoil.core.model.ConnectionStatus
import com.tajchert.trefoil.core.model.ProviderInstance
import com.tajchert.trefoil.core.model.ProviderUsageLimits
import com.tajchert.trefoil.core.model.UsageLimitWindow
import com.tajchert.trefoil.ui.LimitArc
import com.tajchert.trefoil.ui.LimitChip
import com.tajchert.trefoil.ui.LimitPace
import com.tajchert.trefoil.ui.MachineMenuItems
import com.tajchert.trefoil.ui.MachinesScreen
import com.tajchert.trefoil.ui.ShellMenuItems
import com.tajchert.trefoil.ui.Tf
import com.tajchert.trefoil.ui.ThreadList

// Entry points into the Limits & usage screen. DropdownMenu popups are not captured, so the menu items are
// rendered in a Column with the same container color and shape as the real popup, overlaid on the screen.

private fun usageState(): ClientState = ShellFixtures.connected().copy(providers = UsageFixtures.providers)

@Composable
private fun Phone(content: @Composable androidx.compose.foundation.layout.BoxScope.() -> Unit) {
    PinnedTheme(darkTheme = false) { Box(Modifier.fillMaxSize().background(Tf.colors.bg)) { content() } }
}

@Composable
private fun MachinesScreenOf(state: ClientState) =
    MachinesScreen(state, ShellFixtures.saved, onConnect = {}, onForget = {}, onPair = {}, onSsh = {}, onDisconnect = {}, onBack = {}, probes = ShellFixtures.probes)

@Composable
private fun MenuSurface(modifier: Modifier, content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Surface(modifier, color = Tf.colors.sheet, shape = RoundedCornerShape(16.dp), shadowElevation = 3.dp, tonalElevation = 3.dp) {
        Column(Modifier.width(IntrinsicSize.Max).widthIn(min = 112.dp, max = 280.dp).padding(vertical = 8.dp), content = content)
    }
}

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 800)
@Composable fun UsageEntry_MachineCard_Light() = Phone { MachinesScreenOf(usageState()) }

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 800)
@Composable fun UsageEntry_MachineMenu_Light() = Phone {
    val state = usageState()
    MachinesScreenOf(state)
    MenuSurface(Modifier.align(Alignment.TopEnd).padding(top = 150.dp, end = 16.dp)) {
        MachineMenuItems(current = true, state = state, onDisconnect = {}, onForget = {}, close = {})
    }
}

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 800)
@Composable fun UsageEntry_ThreadListMenu_Light() = Phone {
    val state = usageState()
    ThreadList(state, select = {}, create = {}, shell = ShellFixtures.noActions)
    MenuSurface(Modifier.align(Alignment.TopEnd).padding(top = 56.dp, end = 8.dp)) {
        ShellMenuItems(state, ShellFixtures.noActions, close = {})
    }
}

private fun amberState(): ClientState = ShellFixtures.connected().copy(providers = listOf(
    ProviderInstance("claude", "claudeAgent", "Claude", usageLimits = ProviderUsageLimits("", listOf(UsageLimitWindow("weekly", "weekly", "Weekly", 75.0))))))

@Composable
private fun HeaderList(state: ClientState, dark: Boolean = false) = PinnedTheme(darkTheme = dark) {
    Box(Modifier.fillMaxSize().background(Tf.colors.bg)) { ThreadList(state, select = {}, create = {}, shell = ShellFixtures.noActions) }
}

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 400)
@Composable fun UsageEntry_ThreadListHeader_Light() = HeaderList(usageState())

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 400, uiMode = android.content.res.Configuration.UI_MODE_NIGHT_YES)
@Composable fun UsageEntry_ThreadListHeader_Dark() = HeaderList(usageState(), dark = true)

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 400)
@Composable fun UsageEntry_ThreadListHeaderAmber_Light() = HeaderList(amberState())

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 400)
@Composable fun UsageEntry_ThreadListHeaderNoData_Light() = HeaderList(ShellFixtures.connected())

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 400)
@Composable fun UsageEntry_ThreadListHeaderOffline_Light() = HeaderList(usageState().copy(connection = ConnectionStatus.Disconnected, canReadUsage = false))

@PreviewTest @Preview(showBackground = true, widthDp = 320, heightDp = 400)
@Composable fun UsageEntry_ThreadListHeaderNarrow_Light() = HeaderList(usageState())

// The chip alone, with fixed arcs: pace colors do not depend on the render time.
private fun arc(label: String, used: Double, pace: LimitPace) = LimitArc(label, "codex", label, UsageLimitWindow(label, "weekly", "Weekly", used), pace)

private val oneArc = listOf(arc("Claude", 38.0, LimitPace.OnPace))
private val twoArcs = listOf(arc("Claude", 38.0, LimitPace.OnPace), arc("Codex", 80.0, LimitPace.TooFast))
private val threeArcs = listOf(arc("Claude", 38.0, LimitPace.OnPace), arc("Codex", 80.0, LimitPace.TooFast), arc("Grok", 100.0, LimitPace.Reached))
private val fourArcs = listOf(arc("Claude", 12.0, LimitPace.OnPace), arc("Codex", 55.0, LimitPace.TooFast), arc("Grok", 100.0, LimitPace.Reached), arc("Gemini", 91.0, LimitPace.TooFast))

@Composable
private fun ChipGallery(dark: Boolean) = PinnedTheme(darkTheme = dark) {
    Column(Modifier.fillMaxSize().background(Tf.colors.bg).padding(8.dp)) {
        listOf(emptyList(), oneArc, twoArcs, threeArcs, fourArcs).forEach { arcs ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                LimitChip(arcs, showNumber = true, onClick = {})
                LimitChip(arcs, showNumber = false, onClick = {})
            }
        }
    }
}

@PreviewTest @Preview(showBackground = true, widthDp = 160, heightDp = 260)
@Composable fun UsageEntry_LimitChipArcs_Light() = ChipGallery(dark = false)

@PreviewTest @Preview(showBackground = true, widthDp = 160, heightDp = 260, uiMode = android.content.res.Configuration.UI_MODE_NIGHT_YES)
@Composable fun UsageEntry_LimitChipArcs_Dark() = ChipGallery(dark = true)

private fun threeProviderState(): ClientState = ShellFixtures.connected().copy(providers = listOf(
    ProviderInstance("claude", "claudeAgent", "Claude", usageLimits = ProviderUsageLimits("", listOf(UsageLimitWindow("weekly", "weekly", "Weekly", 38.0)))),
    ProviderInstance("codex", "codex", "Codex", usageLimits = ProviderUsageLimits("", listOf(UsageLimitWindow("weekly", "weekly", "Weekly", 80.0)))),
    ProviderInstance("cursor", "cursor", "Grok Build", usageLimits = ProviderUsageLimits("", listOf(UsageLimitWindow("weekly", "weekly", "Weekly", 100.0)))),
))

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 400)
@Composable fun UsageEntry_ThreadListHeaderThreeArcs_Light() = HeaderList(threeProviderState())

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 400, uiMode = android.content.res.Configuration.UI_MODE_NIGHT_YES)
@Composable fun UsageEntry_ThreadListHeaderThreeArcs_Dark() = HeaderList(threeProviderState(), dark = true)

@PreviewTest @Preview(showBackground = true, widthDp = 320, heightDp = 400)
@Composable fun UsageEntry_ThreadListHeaderThreeArcsNarrow_Light() = HeaderList(threeProviderState())
