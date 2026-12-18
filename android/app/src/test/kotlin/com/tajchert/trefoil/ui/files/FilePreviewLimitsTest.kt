package com.tajchert.trefoil.ui.files

import com.tajchert.trefoil.core.model.WorkspaceFileKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FilePreviewLimitsTest {
    @Test fun linesAreNumberedAndAnEmptyFileIsOneEmptyLine() {
        assertEquals(listOf(CodeRow(1, "a"), CodeRow(2, ""), CodeRow(3, "b")), codeRows("a\n\nb"))
        assertEquals(listOf(CodeRow(1, "")), codeRows(""))
        assertEquals(listOf(CodeRow(1, "a"), CodeRow(2, "")), codeRows("a\n"))
    }

    @Test fun aMinifiedLineIsCutIntoUnnumberedRowsWithNothingLost() {
        val line = "x".repeat(FILES_LINE_MAX_CHARS * 2 + 5)
        val rows = codeRows(line + "\nnext")
        assertEquals(listOf(1, null, null, 2), rows.map { it.number })
        assertTrue(rows.all { it.text.length <= FILES_LINE_MAX_CHARS })
        assertEquals(line, rows.take(3).joinToString("") { it.text })
        assertNull(rows[1].number)
    }

    @Test fun aLineOfExactlyTheLimitIsNotCut() {
        assertEquals(1, codeRows("y".repeat(FILES_LINE_MAX_CHARS)).size)
    }

    @Test fun copyAndMarkdownHaveSizeCaps() {
        assertTrue(canCopyContents("x".repeat(FILES_COPY_MAX_CHARS)))
        assertFalse(canCopyContents("x".repeat(FILES_COPY_MAX_CHARS + 1)))
        assertFalse(forcedSource(WorkspaceFileKind.Markdown, "x".repeat(FILES_MARKDOWN_MAX_CHARS)))
        assertTrue(forcedSource(WorkspaceFileKind.Markdown, "x".repeat(FILES_MARKDOWN_MAX_CHARS + 1)))
        assertFalse(forcedSource(WorkspaceFileKind.Html, "x".repeat(FILES_MARKDOWN_MAX_CHARS + 1)))
    }
}
