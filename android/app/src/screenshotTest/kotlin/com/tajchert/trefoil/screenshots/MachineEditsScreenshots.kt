package com.tajchert.trefoil.screenshots

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.android.tools.screenshot.PreviewTest
import com.tajchert.trefoil.ui.MachineEdits
import com.tajchert.trefoil.ui.MachineItemEdits
import com.tajchert.trefoil.ui.MachineMenuItems
import com.tajchert.trefoil.ui.MachinesScreen
import com.tajchert.trefoil.ui.RenameMachineFields
import com.tajchert.trefoil.ui.Tf

private val pinnedLast = ShellFixtures.saved.mapIndexed { index, environment ->
    if (index == ShellFixtures.saved.lastIndex) environment.copy(pinned = true) else environment
}

@Composable
private fun Screen(dark: Boolean = false, content: @Composable androidx.compose.foundation.layout.BoxScope.() -> Unit) {
    PinnedTheme(darkTheme = dark) { Box(Modifier.fillMaxSize().background(Tf.colors.bg)) { content() } }
}

/** The last saved machine is pinned, so it is listed first and carries the pin mark. */
@Composable
private fun PinnedMachines() = MachinesScreen(ShellFixtures.connected(), pinnedLast, onConnect = {}, onForget = {}, onPair = {}, onSsh = {},
    onDisconnect = {}, onBack = {}, probes = ShellFixtures.probes, machineEdits = MachineEdits({ _, _ -> }, { _, _ -> }))

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 800)
@Composable fun MachineEdits_PinnedFirst_Light() = Screen { PinnedMachines() }

@PreviewTest @Preview(showBackground = true, widthDp = 1100, heightDp = 800)
@Composable fun MachineEdits_Inspector_Dark() = Screen(dark = true) { PinnedMachines() }

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 800)
@Composable fun MachineEdits_Menu_Light() = Screen {
    PinnedMachines()
    Surface(Modifier.align(Alignment.TopEnd).padding(top = 150.dp, end = 16.dp), color = Tf.colors.sheet, shape = RoundedCornerShape(16.dp),
        shadowElevation = 3.dp, tonalElevation = 3.dp) {
        Column(Modifier.width(IntrinsicSize.Max).widthIn(min = 112.dp, max = 280.dp).padding(vertical = 8.dp)) {
            MachineMenuItems(current = false, state = ShellFixtures.connected(), onDisconnect = {}, onForget = {},
                edits = MachineItemEdits(pinned = true, rename = {}, togglePin = {}), close = {})
        }
    }
}

// The dialog is a window of its own, which previews do not capture; its body is shown on the sheet color.
@PreviewTest @Preview(showBackground = true, widthDp = 360, heightDp = 150)
@Composable fun MachineEdits_RenameFields_Light() = PinnedTheme(darkTheme = false) {
    Box(Modifier.fillMaxSize().background(Tf.colors.sheet).padding(24.dp)) { RenameMachineFields("Home lab", onName = {}) }
}
