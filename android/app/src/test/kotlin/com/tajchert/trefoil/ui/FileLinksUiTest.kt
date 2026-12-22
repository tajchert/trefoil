package com.tajchert.trefoil.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performFirstLinkClick
import com.tajchert.trefoil.core.model.CheckpointFile
import com.tajchert.trefoil.core.model.CheckpointStatus
import com.tajchert.trefoil.core.model.ThreadCheckpoint
import com.tajchert.trefoil.core.model.TurnFile
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Chat file links: a changed file opens its turn's diff, others the viewer, and neither reaches the platform. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FileLinksUiTest {
    @get:Rule val compose = createComposeRule()

    private val turns = listOf(ThreadCheckpoint("c1", 1, CheckpointStatus.Ready, listOf(CheckpointFile("src/a.ts", "modified", 1, 0)), null))
    private val diffs = mutableListOf<TurnFile>()
    private val viewed = mutableListOf<String>()
    private val external = mutableListOf<String>()

    private fun show(markdown: String, viewer: Boolean = true) = compose.setContent {
        val platform = object : UriHandler { override fun openUri(uri: String) { external += uri } }
        TrefoilTheme {
            val links = rememberFileLinks("/repo", turns, { diffs += it }, if (viewer) ({ viewed += it }) else null)
            CompositionLocalProvider(LocalUriHandler provides platform, LocalFileLinks provides links) { MarkdownContent(markdown) }
        }
    }

    private fun click(text: String) = compose.onNodeWithText(text, substring = true).performFirstLinkClick()

    @Test fun aChangedFileOpensItsTurnDiff() {
        show("[`a.ts`](/repo/src/a.ts:4)")
        click("a.ts")
        assertEquals(listOf(TurnFile(1, "src/a.ts")), diffs)
        assertEquals(emptyList<String>(), viewed)
        assertEquals(emptyList<String>(), external)
    }

    @Test fun anUnchangedFileOpensTheViewer() {
        show("[readme](docs/README.md)")
        click("readme")
        assertEquals(listOf("docs/README.md"), viewed)
        assertEquals(emptyList<TurnFile>(), diffs)
        assertEquals(emptyList<String>(), external)
    }

    @Test fun webLinksStillGoToThePlatform() {
        show("[site](https://example.com/a)")
        click("site")
        assertEquals(listOf("https://example.com/a"), external)
        assertEquals(emptyList<String>(), viewed)
    }

    @Test fun angleBracketWebLinksGoToThePlatformAndBlockedSchemesStayText() {
        show("[site](<https://example.com/a.ts>) [bad](<intent://host/path>)")
        assertEquals(1, linkCount("site bad"))
        click("site bad")
        assertEquals(listOf("https://example.com/a.ts"), external)
        assertEquals(emptyList<String>(), viewed)
    }

    @Test fun withoutAViewerANewCheckpointMakesItsFileALink() {
        var checkpoints by mutableStateOf(emptyList<ThreadCheckpoint>())
        compose.setContent {
            TrefoilTheme {
                val links = rememberFileLinks("/repo", checkpoints, {}, null)
                CompositionLocalProvider(LocalFileLinks provides links) { MarkdownContent("[a](src/a.ts)") }
            }
        }
        assertEquals(0, linkCount("a"))
        checkpoints = turns
        compose.waitForIdle()
        assertEquals(1, linkCount("a"))
        checkpoints = emptyList()
        compose.waitForIdle()
        assertEquals(0, linkCount("a"))
    }

    @Test fun unsafeDestinationsAndUnopenableFilesAreNotLinks() {
        show("[a](../x.ts) [b](/etc/passwd) [c](intent://x) [d](file:///etc/hosts)")
        assertEquals(0, linkCount("a b c d"))
    }

    @Test fun withoutAViewerOnlyChangedFilesAreLinks() {
        show("[readme](docs/README.md) [a](src/a.ts)", viewer = false)
        assertEquals(1, linkCount("readme a"))
    }

    private fun linkCount(text: String): Int = compose.onNodeWithText(text).fetchSemanticsNode().config[SemanticsProperties.Text]
        .sumOf { it.getLinkAnnotations(0, it.length).size }
}
