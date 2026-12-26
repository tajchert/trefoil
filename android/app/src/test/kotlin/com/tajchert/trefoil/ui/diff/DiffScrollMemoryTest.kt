package com.tajchert.trefoil.ui.diff

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.tajchert.trefoil.core.model.CheckpointStatus
import com.tajchert.trefoil.core.model.DiffChange
import com.tajchert.trefoil.core.model.DiffDocument
import com.tajchert.trefoil.core.model.DiffFile
import com.tajchert.trefoil.core.model.DiffLineKind
import com.tajchert.trefoil.core.model.DiffRow
import com.tajchert.trefoil.core.model.ThreadCheckpoint
import com.tajchert.trefoil.ui.TrefoilTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp")
class DiffScrollMemoryTest {
    @get:Rule val compose = createComposeRule()

    /** A test file of [LINES] lines, then a source file of [LINES] lines. */
    private val document: DiffDocument = run {
        val rows = ArrayList<DiffRow>()
        val files = listOf("src/a.test.ts" to true, "src/b.ts" to false).mapIndexed { index, (path, isTest) ->
            val first = rows.size
            rows += DiffRow.FileHeader(rows.size.toLong(), index)
            repeat(LINES) { rows += DiffRow.Line(rows.size.toLong(), index, DiffLineKind.Add, null, it + 1, "$path line $it") }
            DiffFile(index, path, change = DiffChange.Modified, additions = LINES, deletions = 0, firstRowIndex = first, endRowIndex = rows.size, isTest = isTest)
        }
        DiffDocument(files = files, rows = rows)
    }

    @Test fun anAnchorKeepsItsLineWhenHidingTestFilesMovesTheRows() {
        val all = document.arrangedForReview(hideTests = false)
        val open: (Int) -> Boolean = { false }
        val source = all.files.first { it.path == "src/b.ts" }
        val index = diffItemIndexOfFile(all, source.index, open)!! + 31
        val anchor = all.anchorAt(index, 7, open)!!
        assertEquals(DiffAnchor("src/b.ts", 31, 7), anchor)

        val hidden = document.arrangedForReview(hideTests = true)
        val (at, offset) = hidden.positionOf(anchor, open)!!
        assertEquals("src/b.ts line 30", (hidden.rows[at] as DiffRow.Line).text)
        assertEquals(7, offset)
        assertNull(hidden.positionOf(DiffAnchor("src/a.test.ts", 3, 0), open))
    }

    @Test fun aFoldedFileRestoresToItsShowRow() {
        val folded: (Int) -> Boolean = { true }
        val anchor = document.anchorAt(1, 3, folded)!!
        assertEquals(document.files[0].path, anchor.path)
        assertEquals(1 to 3, document.positionOf(anchor, folded))
    }

    @Test fun theScreenReturnsToTheSavedLineAndSavesItOnLeaving() {
        val slot = DiffScrollSlot(DiffAnchor("src/b.ts", 101, 0))
        var shown by mutableStateOf(true)
        compose.setContent {
            TrefoilTheme {
                if (shown) ChangesContent(
                    listOf(ThreadCheckpoint("c1", 1, CheckpointStatus.Ready, emptyList())), 1, {}, TurnDiffState.Loaded(document),
                    offline = false, onReload = {}, hideTests = false, onHideTestsChange = {}, wrap = false, onWrapChange = {}, onClose = null,
                    scroll = slot,
                )
            }
        }
        compose.onNodeWithText("src/b.ts line 100", substring = true).assertIsDisplayed()
        slot.anchor = null
        compose.runOnIdle { shown = false }
        compose.waitForIdle()
        assertEquals(DiffAnchor("src/b.ts", 101, 0), slot.anchor)
    }

    @Test fun onlyRecentPlacesAreKeptAndAForgottenMachinesAreDropped() {
        val memory = ChangesScrollMemory()
        val used = memory.slot("env", "t", 1)
        val idle = memory.slot("env", "t", 2)
        val other = memory.slot("other", "t", 1)
        repeat(30) {
            memory.slot("env", "t", 100 + it)
            memory.slot("env", "t", 1)
            memory.slot("other", "t", 1)
        }
        assertSame(used, memory.slot("env", "t", 1))
        assertNotSame(idle, memory.slot("env", "t", 2))
        memory.forget("env")
        assertNotSame(used, memory.slot("env", "t", 1))
        assertSame(other, memory.slot("other", "t", 1))
    }

    private companion object { const val LINES = 200 }
}
