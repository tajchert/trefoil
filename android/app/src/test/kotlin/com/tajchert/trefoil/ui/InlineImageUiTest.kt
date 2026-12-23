package com.tajchert.trefoil.ui

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.downloads.*
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class InlineImageUiTest {
    @get:Rule val compose = createComposeRule()
    private val shot = RemoteFileReference(path = "/fixture/screenshot.png", fileName = "screenshot.png", mimeType = "image/png")
    private val message = ConversationMessage("a", "assistant", "Here is the result: `/fixture/screenshot.png`\n\nAlso `/fixture/notes.txt`")

    private fun ui(client: ImageClient, downloads: Map<DownloadKey, FileDownloadState> = emptyMap(), onDownload: (String, String, RemoteFileReference) -> Unit = { _, _, _ -> }) =
        FileDownloadUi("fixture", "thread", true, downloads, onDownload, imageLoader = InlineImageLoader(client))

    @Test fun rendersImageInlineAndKeepsExplicitDownload() {
        var requested: RemoteFileReference? = null
        val client = ImageClient(fixturePng(480, 300))
        compose.setContent { TrefoilTheme(darkTheme = true) { CompositionLocalProvider(LocalFileDownloadUi provides ui(client, onDownload = { _, _, r -> requested = r })) {
            Box(Modifier.size(390.dp, 520.dp).background(Tf.colors.bg).padding(16.dp)) { MessageFileCards(message) }
        } } }
        compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription("screenshot.png").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        compose.onNodeWithText("notes.txt").assertExists()
        compose.onNodeWithText("screenshot.png").assertDoesNotExist()
        compose.onNodeWithContentDescription("Download screenshot.png").performClick()
        assertEquals(shot.path, requested?.path)
        val output = File("build/reports/ui/design-thread-image-dark.png").apply { parentFile?.mkdirs() }
        output.outputStream().use { compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }
        assertTrue(output.length() > 0)
    }

    @Test fun markdownImageDrawsInPlaceAndLeavesTheTrailingListToOtherFiles() {
        val client = ImageClient(fixturePng(200, 120))
        val inline = ConversationMessage("a", "assistant", "Here is the result:\n\n![Fixture caption](/fixture/screenshot.png)\n\nAlso [notes](/fixture/notes.txt)")
        compose.setContent { TrefoilTheme { CompositionLocalProvider(LocalFileDownloadUi provides ui(client)) {
            Column { MarkdownContent(inline.text); MessageFileCards(inline) }
        } } }
        compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription("screenshot.png").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithContentDescription("screenshot.png").assertCountEquals(1)
        compose.onNodeWithText("Fixture caption").assertExists()
        compose.onNodeWithText("![", substring = true).assertDoesNotExist()
        compose.onNodeWithText("notes.txt").assertExists()
        compose.onNodeWithText("screenshot.png").assertDoesNotExist()
        assertEquals(1, client.requests)
    }

    @Test fun markdownImageWithoutALoaderIsALabelAndKeepsItsCard() {
        val inline = ConversationMessage("a", "assistant", "![](/fixture/screenshot.png)")
        compose.setContent { TrefoilTheme { CompositionLocalProvider(LocalFileDownloadUi provides FileDownloadUi("fixture", "thread", true)) {
            Column { MarkdownContent(inline.text); MessageFileCards(inline) }
        } } }
        compose.onNodeWithText("Image: screenshot.png").assertExists()
        compose.onNodeWithText("screenshot.png").assertExists()
    }

    @Test fun tappingOpensFullScreen() {
        val client = ImageClient(fixturePng(100, 100))
        compose.setContent { TrefoilTheme { CompositionLocalProvider(LocalFileDownloadUi provides ui(client)) { InlineOrCard(shot) } } }
        compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription("screenshot.png").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("screenshot.png").performClick()
        compose.onNodeWithContentDescription("Close image").assertExists()
    }

    @Test fun doubleTapZoomsTheFullScreenImageAndBackWithoutClosingIt() {
        val client = ImageClient(fixturePng(200, 100))
        compose.setContent { TrefoilTheme { CompositionLocalProvider(LocalFileDownloadUi provides ui(client)) { InlineOrCard(shot) } } }
        compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription("screenshot.png").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("screenshot.png").performClick()
        val full = compose.onNode(hasContentDescription("screenshot.png") and hasAnyAncestor(isDialog()))
        // A point in the black letterbox that the zoomed picture covers.
        fun letterbox() = compose.onNode(isDialog()).captureToImage().toPixelMap().let { it[it.width / 2, it.height / 2 - it.width * 2 / 5] }
        assertEquals(Color.Black, letterbox())
        full.performTouchInput { doubleClick(center) }
        compose.waitForIdle()
        assertNotEquals(Color.Black, letterbox())
        full.performTouchInput { doubleClick(center) }
        compose.waitForIdle()
        assertEquals(Color.Black, letterbox())
        compose.onNodeWithContentDescription("Close image").performClick()
        compose.onNodeWithContentDescription("Close image").assertDoesNotExist()
    }

    @Test fun failureFallsBackToDownloadCard() {
        val client = ImageClient(ByteArray(0), fail = true)
        compose.setContent { TrefoilTheme { CompositionLocalProvider(LocalFileDownloadUi provides ui(client)) { InlineOrCard(shot) } } }
        compose.waitUntil(5_000) { compose.onAllNodesWithText("screenshot.png").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Download screenshot.png").assertExists()
    }

    @Test fun imageOnlyActivityShowsItsThumbnailBelowTheRowAndOpensViewer() {
        val client = ImageClient(fixturePng(100, 100))
        compose.setContent { TrefoilTheme { CompositionLocalProvider(LocalFileDownloadUi provides ui(client)) {
            WorkGroup(listOf(ToolActivity("image", "View image", status = "completed", images = listOf(shot))))
        } } }
        compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription("screenshot.png").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("screenshot.png").performClick()
        compose.onNodeWithContentDescription("Close image").assertExists()
    }

    @Test fun commandOutputAndImageBothRenderAndDownloadUsesReference() {
        var requested: RemoteFileReference? = null
        val client = ImageClient(fixturePng(100, 100))
        compose.setContent { TrefoilTheme { CompositionLocalProvider(LocalFileDownloadUi provides ui(client, onDownload = { _, _, r -> requested = r })) {
            WorkGroup(listOf(ToolActivity("command", "Run", kind = "command_execution", status = "completed", output = "Fixture output", images = listOf(shot))))
        } } }
        compose.onNode(SemanticsMatcher("expand details") { it.config.getOrNull(SemanticsActions.OnClick)?.label == "Expand details" }).performClick()
        compose.onNodeWithText("Fixture output").assertExists()
        compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription("Download screenshot.png").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Download screenshot.png").performClick()
        assertEquals(shot, requested)
    }
}
