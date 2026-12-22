package com.tajchert.trefoil.screenshots

import android.content.res.Configuration
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.android.tools.screenshot.PreviewTest
import com.tajchert.trefoil.core.model.ClientState
import com.tajchert.trefoil.core.model.ThreadGroup
import com.tajchert.trefoil.ui.AddToGroupContent
import com.tajchert.trefoil.ui.GroupHeadingMenu
import com.tajchert.trefoil.ui.ThreadGroupMenuItems
import com.tajchert.trefoil.ui.SwipeAction
import com.tajchert.trefoil.ui.SwipeActions
import com.tajchert.trefoil.ui.SwipeActionsSettings
import com.tajchert.trefoil.ui.Tf
import com.tajchert.trefoil.ui.ThreadList

private val launch = ThreadGroup("launch", "Launch week")

/** Groups on, so headings carry their menu and the selection bar offers group membership. */
private fun editableState(): ClientState = ScreenshotFixtures.connectedState(
    listOf(
        ScreenshotFixtures.thread("g-1", "Prepare release notes", updatedMinutesAgo = 4, latestMessage = "Drafting highlights for v0.32.", branch = "docs/release").copy(group = launch),
        ScreenshotFixtures.thread("g-2", "Check Android thread grouping", project = ScreenshotFixtures.website, updatedMinutesAgo = 18, latestMessage = "Connector outline looks crisp.", branch = "feat/groups").copy(group = launch),
        ScreenshotFixtures.thread("solo", "Investigate background sync", updatedMinutesAgo = 11, latestMessage = "No regressions in resume tests."),
    ),
).copy(threadGroupsSupported = true, threadGroupsEnabled = true, threadActionsConfigured = true)

/** Stands in for the dialog window, which is what gives these bodies their text colour. */
@Composable
private fun DialogBody(content: @Composable () -> Unit) {
    Surface(Modifier.fillMaxSize(), color = Tf.colors.bg, contentColor = Tf.colors.text) { Box(Modifier.padding(24.dp)) { content() } }
}

@PreviewTest
@Preview(showBackground = true, widthDp = 360, heightDp = 640)
@Composable
fun ThreadList_GroupEditing_Light() {
    PinnedTheme(darkTheme = false) { ThreadList(editableState(), select = {}, create = {}) }
}

@PreviewTest
@Preview(showBackground = true, widthDp = 360, heightDp = 640)
@Composable
fun ThreadList_Selection_Light() {
    PinnedTheme(darkTheme = false) { ThreadList(editableState(), select = {}, create = {}, initialSelection = listOf("g-1", "solo")) }
}

@PreviewTest
@Preview(showBackground = true, widthDp = 360, heightDp = 640, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun ThreadList_Selection_Dark() {
    PinnedTheme(darkTheme = true) { ThreadList(editableState(), select = {}, create = {}, initialSelection = listOf("g-1", "solo")) }
}

@Composable
private fun SwipeSettings(dark: Boolean) {
    PinnedTheme(darkTheme = dark) {
        DialogBody { SwipeActionsSettings(SwipeActions(SwipeAction.Settle, SwipeAction.Snooze)) {} }
    }
}

@PreviewTest
@Preview(showBackground = true, widthDp = 360, heightDp = 760)
@Composable
fun ThreadList_SwipeSettings_Light() = SwipeSettings(dark = false)

@PreviewTest
@Preview(showBackground = true, widthDp = 360, heightDp = 760, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun ThreadList_SwipeSettings_Dark() = SwipeSettings(dark = true)

@PreviewTest
@Preview(showBackground = true, widthDp = 360, heightDp = 320)
@Composable
fun ThreadList_AddToGroup_Light() {
    PinnedTheme(darkTheme = false) {
        DialogBody {
            AddToGroupContent(listOf(launch, ThreadGroup("cleanup", "Release polish")), enabled = true, name = "", onNameChange = {}, onPick = { _ -> })
        }
    }
}

@PreviewTest
@Preview(showBackground = true, widthDp = 360, heightDp = 320)
@Composable
fun ThreadList_GroupMenu_Light() {
    PinnedTheme(darkTheme = false) {
        DialogBody {
            Column { ThreadGroupMenuItems(GroupHeadingMenu("Pin group", "Settle group", "Snooze group…"), enabled = true, configured = true, {}, {}, {}, {}, {}, {}) }
        }
    }
}

@PreviewTest
@Preview(showBackground = true, widthDp = 360, heightDp = 320, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun ThreadList_GroupMenu_Dark() {
    PinnedTheme(darkTheme = true) {
        DialogBody {
            Column { ThreadGroupMenuItems(GroupHeadingMenu("Pin group", "Settle group", "Snooze group…"), enabled = true, configured = true, {}, {}, {}, {}, {}, {}) }
        }
    }
}
