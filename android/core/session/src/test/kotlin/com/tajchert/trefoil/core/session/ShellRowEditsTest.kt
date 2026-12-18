package com.tajchert.trefoil.core.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** In-place shell row edits ([ShellRowEdits]) used by the shell delta flush. */
class ShellRowEditsTest {
    private data class Row(val id: String, val value: Int)

    @Test fun anUpdateReplacesItsRowInPlaceAndKeepsTheOthers() {
        val source = (0 until 5).map { Row("t$it", it) }
        val edits = ShellRowEdits(source) { it.id }
        val replaced = edits.upsert(Row("t2", 20))
        assertEquals(Row("t2", 2), replaced)
        assertEquals(listOf(0, 1, 20, 3, 4), edits.result.map { it.value })
        assertSame(source[3], edits.result[3])
        assertEquals(source.size, source.toList().size)
        // The source list is never changed.
        assertEquals(2, source[2].value)
    }

    @Test fun aNewRowIsAppendedAndFoundAfterwards() {
        val edits = ShellRowEdits(listOf(Row("a", 1))) { it.id }
        assertNull(edits.upsert(Row("b", 2)))
        assertEquals(Row("b", 2), edits.single("b"))
        assertEquals(Row("b", 2), edits.upsert(Row("b", 3)))
        assertEquals(listOf(Row("a", 1), Row("b", 3)), edits.result)
    }

    @Test fun nothingChangedReturnsTheSourceItself() {
        val source = listOf(Row("a", 1))
        val edits = ShellRowEdits(source) { it.id }
        edits.removeIf { it.id == "zz" }
        assertSame(source, edits.result)
    }

    @Test fun aRowListedTwiceIsRemovedAndAppendedAsBefore() {
        val edits = ShellRowEdits(listOf(Row("a", 1), Row("b", 2), Row("a", 3))) { it.id }
        assertNull(edits.single("a"))
        assertNull(edits.upsert(Row("a", 4)))
        assertEquals(listOf(Row("b", 2), Row("a", 4)), edits.result)
        assertEquals(Row("a", 4), edits.single("a"))
    }

    @Test fun removalRebuildsTheIndex() {
        val edits = ShellRowEdits(listOf(Row("a", 1), Row("b", 2), Row("c", 3))) { it.id }
        edits.upsert(Row("c", 30))
        edits.removeIf { it.id == "a" }
        edits.replace("c", Row("c", 31))
        assertEquals(listOf(Row("b", 2), Row("c", 31)), edits.result)
    }
}
