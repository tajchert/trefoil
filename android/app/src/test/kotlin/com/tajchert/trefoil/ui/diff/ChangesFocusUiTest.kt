package com.tajchert.trefoil.ui.diff

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.tajchert.trefoil.core.model.CheckpointStatus
import com.tajchert.trefoil.core.model.ClientState
import com.tajchert.trefoil.core.model.ConnectionStatus
import com.tajchert.trefoil.core.model.DiffChange
import com.tajchert.trefoil.core.model.DiffDocument
import com.tajchert.trefoil.core.model.DiffFile
import com.tajchert.trefoil.core.model.DiffRow
import com.tajchert.trefoil.core.model.ThreadCheckpoint
import com.tajchert.trefoil.ui.TrefoilTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp")
class ChangesFocusUiTest {
    @get:Rule val compose = createComposeRule()

    private val turns = listOf(2, 1).map { ThreadCheckpoint("c$it", it, CheckpointStatus.Ready, emptyList()) }
    private val document = DiffDocument(
        files = listOf(DiffFile(0, "src/a.ts", change = DiffChange.Modified, additions = 0, deletions = 0, firstRowIndex = 0, endRowIndex = 1)),
        rows = listOf<DiffRow>(DiffRow.FileHeader(0L, 0)),
    )
    private var selected by mutableStateOf(2)

    private fun show(focus: ChangesFocus) = compose.setContent {
        TrefoilTheme {
            ChangesContent(
                turns, selected, { selected = it }, TurnDiffState.Loaded(document), offline = false, onReload = {},
                hideTests = false, onHideTestsChange = {}, wrap = false, onWrapChange = {}, onClose = null, focus = focus,
            )
        }
    }

    @Test fun aRequestWaitsForItsOwnTurnAndIsAnsweredOnce() {
        val focus = ChangesFocus(1, "src/a.ts", 1)
        show(focus)
        compose.waitForIdle()
        assertFalse(focus.scrolled)
        selected = 1
        compose.waitForIdle()
        assertTrue(focus.scrolled)
    }

    @Test fun whereFilesStartCollapsedALinkedOneStillOpens() {
        val folded = DiffDocument(
            files = listOf("src/a.ts", "src/b.ts").mapIndexed { i, path ->
                DiffFile(i, path, change = DiffChange.Modified, additions = 1, deletions = 0, firstRowIndex = i * 2, endRowIndex = i * 2 + 2)
            },
            rows = listOf(0, 1).flatMap { i -> listOf(DiffRow.FileHeader(i * 2L, i), DiffRow.Notice(i * 2L + 1, i, "body $i")) },
        )
        compose.setContent {
            TrefoilTheme {
                CompositionLocalProvider(LocalDiffFoldPreference provides DiffFoldPreference(startCollapsed = true)) {
                    ChangesContent(
                        turns, 1, {}, TurnDiffState.Loaded(folded), offline = false, onReload = {},
                        hideTests = false, onHideTestsChange = {}, wrap = false, onWrapChange = {}, onClose = null,
                        focus = ChangesFocus(1, "src/b.ts", 1),
                    )
                }
            }
        }
        compose.onNodeWithText("body 1").assertIsDisplayed()
        compose.onNodeWithText("body 0").assertDoesNotExist()
    }

    @Test fun flippingTheWhitespaceChoiceReadsTheTurnAgain() {
        var ignore by mutableStateOf(false)
        val reads = mutableListOf<Pair<Int, Boolean>>()
        val state = ClientState(connection = ConnectionStatus.Connected, selectedThreadId = "t", checkpoints = turns)
        compose.setContent {
            TrefoilTheme {
                ChangesScreen(state, ChangesUi({ turn, whitespace -> reads += turn to whitespace; document }, ignoreWhitespace = ignore), 2, {}, null)
            }
        }
        compose.waitForIdle()
        assertEquals(listOf(2 to false), reads)
        ignore = true
        compose.waitForIdle()
        assertEquals(listOf(2 to false, 2 to true), reads)
    }

    @Test fun anEmptyTurnWithWhitespaceIgnoredOffersToShowIt() {
        var ignore by mutableStateOf(true)
        var offline by mutableStateOf(true)
        compose.setContent {
            TrefoilTheme {
                ChangesContent(
                    turns, 1, {}, TurnDiffState.Loaded(DiffDocument.Empty), offline = offline, onReload = {},
                    hideTests = false, onHideTestsChange = {}, wrap = false, onWrapChange = {}, onClose = null,
                    ignoreWhitespace = ignore, onIgnoreWhitespaceChange = { ignore = it },
                )
            }
        }
        compose.onNodeWithText("No file changes").assertIsDisplayed()
        compose.onNodeWithText("Show whitespace").assertIsNotEnabled()
        offline = false
        compose.onNodeWithText("Show whitespace").performClick()
        compose.waitForIdle()
        assertFalse(ignore)
        compose.onNodeWithText("This turn did not change any files.").assertIsDisplayed()
    }
}
