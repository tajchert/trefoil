package com.tajchert.trefoil.screenshots

import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.android.tools.screenshot.PreviewTest
import com.tajchert.trefoil.core.model.ConversationMessage
import com.tajchert.trefoil.core.model.Project
import com.tajchert.trefoil.share.IncomingShare
import com.tajchert.trefoil.ui.IncomingShareContent
import com.tajchert.trefoil.ui.MessageRow
import com.tajchert.trefoil.ui.ReadAloudUi
import com.tajchert.trefoil.ui.ShareMachine

@Composable
private fun Frame(dark: Boolean = false, content: @Composable () -> Unit) {
    PinnedTheme(darkTheme = dark) { Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.background) { content() } }
}

private val machines = listOf(ShareMachine("env-1", "Studio Mac"), ShareMachine("env-2", "Home server"))
private val projects = listOf(Project("p1", "trefoil", "/Users/me/coding/priv/trefoil"), Project("p2", "kanarek", "/Users/me/coding/priv/kanarek"))
private val images = listOf(Uri.parse("content://media/1"), Uri.parse("content://media/2"))

@Composable
private fun Sheet(
    share: IncomingShare, dark: Boolean, connecting: Boolean = false, connected: Boolean = true, canAttach: Boolean = true,
    blocked: Boolean = false, switchTo: ShareMachine? = null,
) = Frame(dark) {
    Column(Modifier.padding(vertical = 8.dp)) {
        IncomingShareContent(share, machines, "env-1", connecting, connected, if (connected) projects else emptyList(), "p1", canAttach, draftsLoaded = true, {}, {}, {}, {},
            imagesBlocked = blocked, switchTo = switchTo, currentName = "Studio Mac")
    }
}

private val linkShare = IncomingShare("Interesting read\n\nhttps://example.com/article/12345", emptyList(), 0, false)
private val mixedShare = IncomingShare("Screenshots of the broken layout", images, 2, false)

@PreviewTest @Preview(showBackground = true, widthDp = 400)
@Composable
fun IncomingShare_Link_Light() = Sheet(linkShare, false)

@PreviewTest @Preview(showBackground = true, widthDp = 400)
@Composable
fun IncomingShare_Link_Dark() = Sheet(linkShare, true)

@PreviewTest @Preview(showBackground = true, widthDp = 400)
@Composable
fun IncomingShare_ImagesAndSkipped_Light() = Sheet(mixedShare, false)

@PreviewTest @Preview(showBackground = true, widthDp = 400)
@Composable
fun IncomingShare_ImagesUnsupported_Dark() = Sheet(mixedShare, true, canAttach = false)

@PreviewTest @Preview(showBackground = true, widthDp = 400)
@Composable
fun IncomingShare_Connecting_Light() = Sheet(linkShare, false, connecting = true, connected = false)

@PreviewTest @Preview(showBackground = true, widthDp = 400)
@Composable
fun IncomingShare_NotConnected_Dark() = Sheet(IncomingShare(null, images, 0, false), true, connected = false)

@PreviewTest @Preview(showBackground = true, widthDp = 400)
@Composable
fun IncomingShare_ConfirmSwitch_Light() = Sheet(linkShare, false, switchTo = machines[1])

@PreviewTest @Preview(showBackground = true, widthDp = 400)
@Composable
fun IncomingShare_ImagesBlocked_Dark() = Sheet(mixedShare, true, canAttach = false, blocked = true)

private val answer = ConversationMessage("m1", "assistant", "Here is the plan: first update the manifest, then add the parser.")

@Composable
private fun Row(dark: Boolean, speaking: Boolean) = Frame(dark) {
    Column(Modifier.padding(16.dp)) {
        MessageRow(answer, stacked = false, showMetadata = true, readAloud = ReadAloudUi(speakingId = if (speaking) "m1" else null))
    }
}

@PreviewTest @Preview(showBackground = true, widthDp = 400)
@Composable
fun ReadAloud_Idle_Light() = Row(false, false)

@PreviewTest @Preview(showBackground = true, widthDp = 400)
@Composable
fun ReadAloud_Speaking_Dark() = Row(true, true)
