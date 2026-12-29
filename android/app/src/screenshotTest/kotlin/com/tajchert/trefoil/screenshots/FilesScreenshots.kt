package com.tajchert.trefoil.screenshots

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import com.android.tools.screenshot.PreviewTest
import com.tajchert.trefoil.core.model.WorkspaceEntry
import com.tajchert.trefoil.core.model.WorkspaceFileContent
import com.tajchert.trefoil.core.model.WorkspaceFileKind
import com.tajchert.trefoil.core.model.WorkspaceFilesFailure
import com.tajchert.trefoil.ui.Tf
import com.tajchert.trefoil.ui.files.DocumentFolder
import com.tajchert.trefoil.ui.files.FilePreviewScreen
import com.tajchert.trefoil.ui.files.FilePreviewState
import com.tajchert.trefoil.ui.files.FilesTreeScreen
import com.tajchert.trefoil.ui.files.FilesTreeState

/** Fixture data only: made-up paths and file contents. */
private object FilesFixtures {
    private val root = listOf(
        WorkspaceEntry("src", true), WorkspaceEntry("docs", true), WorkspaceEntry("node_modules", true, ignored = true),
        WorkspaceEntry("README.md", false), WorkspaceEntry("build.gradle.kts", false), WorkspaceEntry(".gitignore", false, ignored = true),
    )
    private val src = listOf(
        WorkspaceEntry("src/ui", true), WorkspaceEntry("src/Main.kt", false), WorkspaceEntry("src/Session.kt", false),
    )
    val tree = FilesTreeState(directories = mapOf("" to root, "src" to src), expanded = setOf("src"))
    val offlineError = FilesTreeState(errors = mapOf("" to WorkspaceFilesFailure.Unanswered))
    val searching = FilesTreeState(
        directories = tree.directories, query = "main",
        results = listOf(WorkspaceEntry("src/Main.kt", false), WorkspaceEntry("src/ui/MainScreen.kt", false), WorkspaceEntry("docs/main-flow", true)),
    )
    val kotlinSource = """
        package demo

        /** Greets [name]. */
        fun greet(name: String): String {
            val text = "Hello, ${'$'}name"
            return text.trim()
        }

        fun main() {
            println(greet("Trefoil"))
        }
    """.trimIndent()
    val markdown = "# Demo\n\nA short readme with a list:\n\n- first item\n- second item\n\nSee `build.gradle.kts` for the build."

    fun text(path: String, kind: WorkspaceFileKind, contents: String, truncated: Boolean = false) =
        FilePreviewState.Text(path, kind, WorkspaceFileContent(path, contents, contents.length.toLong(), truncated, readOnly = false))
}

@Composable
private fun FilesShot(dark: Boolean = false, content: @Composable () -> Unit) {
    PinnedTheme(darkTheme = dark) {
        Column(Modifier.fillMaxSize().background(Tf.colors.bg)) { content() }
    }
}

@Composable
private fun TreeShot(tree: FilesTreeState, connected: Boolean = true) =
    Column(Modifier.fillMaxSize()) { FilesTreeScreen(tree, connected, "trefoil", {}, {}, {}, {}, {}, {}) }

@Composable
private fun PreviewShot(preview: FilePreviewState, connected: Boolean = true) =
    Column(Modifier.fillMaxSize()) { FilePreviewScreen(preview, connected, {}, {}, {}) }

/* ---------- Tree ---------- */

@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 720)
@Composable
fun Files_Tree_Light() { FilesShot { TreeShot(FilesFixtures.tree) } }

@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 720, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun Files_Tree_Dark() { FilesShot(dark = true) { TreeShot(FilesFixtures.tree) } }

@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 720)
@Composable
fun Files_Search_Light() { FilesShot { TreeShot(FilesFixtures.searching) } }

@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 720)
@Composable
fun Files_OfflineError_Light() { FilesShot { TreeShot(FilesFixtures.offlineError, connected = false) } }

/* ---------- Preview ---------- */

@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 720)
@Composable
fun Files_Text_Light() { FilesShot { PreviewShot(FilesFixtures.text("src/Main.kt", WorkspaceFileKind.Text, FilesFixtures.kotlinSource)) } }

@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 720, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun Files_Text_Dark() { FilesShot(dark = true) { PreviewShot(FilesFixtures.text("src/Main.kt", WorkspaceFileKind.Text, FilesFixtures.kotlinSource, truncated = true)) } }

@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 720)
@Composable
fun Files_Markdown_Light() { FilesShot { PreviewShot(FilesFixtures.text("docs/README.md", WorkspaceFileKind.Markdown, FilesFixtures.markdown)) } }

@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 720)
@Composable
fun Files_Binary_Light() { FilesShot { PreviewShot(FilePreviewState.Failed("src/app.bin", WorkspaceFilesFailure.Binary)) } }

@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 720)
@Composable
fun Files_Offline_Light() { FilesShot { PreviewShot(FilePreviewState.Failed("src/Main.kt", WorkspaceFilesFailure.Unanswered), connected = false) } }

private val documentMarkdown = "# Guide\n\nSee [the API notes](../api.md) and [the build](../../build.gradle.kts).\n\n![Flow](img/flow.png)"

@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 720)
@Composable
fun Files_MarkdownDocument_Light() {
    val image = android.graphics.Bitmap.createBitmap(320, 160, android.graphics.Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF5B7F6E.toInt()) }
    FilesShot {
        DocumentFolder("/repo", "docs/guide/README.md", true, {}, { image }, { image }) {
            PreviewShot(FilesFixtures.text("docs/guide/README.md", WorkspaceFileKind.Markdown, documentMarkdown))
        }
    }
}
