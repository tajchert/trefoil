package com.tajchert.trefoil.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class UsageLimitReorderTest {
    private val moves = mutableListOf<Pair<Int, Int>>()

    /** Three 100px cards in a list, 10px apart: a 0..100, b 110..210, c 220..320. */
    private fun list() = LimitReorderState().apply {
        update(listOf("a", "b", "c"), singleColumn = true)
        gapPx = 10f
        onMove = { from, to -> moves += from to to }
        listOf("a", "b", "c").forEachIndexed { i, id -> slots[id] = Rect(0f, i * 110f, 200f, i * 110f + 100f) }
    }

    /** Two columns: a b / c d, each 100x100 with 10px gaps. */
    private fun grid() = LimitReorderState().apply {
        update(listOf("a", "b", "c", "d"), singleColumn = false)
        onMove = { from, to -> moves += from to to }
        listOf("a", "b", "c", "d").forEachIndexed { i, id -> slots[id] = Rect(i % 2 * 110f, i / 2 * 110f, i % 2 * 110f + 100f, i / 2 * 110f + 100f) }
    }

    @Test fun `dropping on another card moves it there and the others slide meanwhile`() {
        val state = list()
        val drag = state.start("a")
        state.drag(drag, Offset(0f, 230f))
        assertEquals(Offset(0f, 230f), state.offset)
        assertEquals(Offset(0f, -110f), state.shift("b"))
        assertEquals(Offset(0f, -110f), state.shift("c"))
        state.end(drag, commit = true)
        assertEquals(listOf(0 to 2), moves)
        assertNull(state.dragging)
        assertEquals(Offset.Zero, state.offset)
    }

    @Test fun `a cancelled drag and a drop in place save nothing`() {
        val state = list()
        val cancelled = state.start("a")
        state.drag(cancelled, Offset(0f, 230f))
        state.end(cancelled, commit = false)
        val inPlace = state.start("b")
        state.drag(inPlace, Offset(0f, 5f))
        state.end(inPlace, commit = true)
        assertEquals(emptyList<Pair<Int, Int>>(), moves)
    }

    @Test fun `a list only looks at the height and clamps past both ends`() {
        val state = list()
        val up = state.start("c")
        state.drag(up, Offset(-500f, -900f))
        state.end(up, commit = true)
        val down = state.start("a")
        state.drag(down, Offset(500f, 900f))
        state.end(down, commit = true)
        assertEquals(listOf(2 to 0, 0 to 2), moves)
    }

    @Test fun `a grid card slides to the slot of the card before it`() {
        val state = grid()
        val drag = state.start("d")
        state.drag(drag, Offset(-110f, -110f))
        assertEquals(Offset(110f, 0f), state.shift("a"))
        assertEquals(Offset(-110f, 110f), state.shift("b"))
        assertEquals(Offset(110f, 0f), state.shift("c"))
        state.end(drag, commit = true)
        assertEquals(listOf(3 to 0), moves)
    }

    @Test fun `only the gesture that picked the card up moves or drops it`() {
        val state = list()
        val first = state.start("a")
        assertNotNull(first)
        assertNull(state.start("b"))
        assertNull(state.start("a"))
        state.drag(Any(), Offset(0f, 230f))
        state.drag(null, Offset(0f, 230f))
        state.end(null, commit = true)
        assertEquals("a", state.dragging)
        assertEquals(Offset.Zero, state.offset)
        state.end(first, commit = true)
        // A late callback of the finished gesture does not touch the next one.
        val second = state.start("b")
        state.drag(first, Offset(0f, 110f))
        state.end(first, commit = true)
        assertEquals("b", state.dragging)
        state.end(second, commit = true)
        assertEquals(emptyList<Pair<Int, Int>>(), moves)
    }

    @Test fun `a held card that leaves the screen is let go without saving`() {
        val state = list()
        val drag = state.start("a")
        state.drag(drag, Offset(0f, 230f))
        state.dispose("a")
        assertNull(state.dragging)
        assertEquals(Offset.Zero, state.shift("b"))
        state.end(drag, commit = true)
        assertEquals(emptyList<Pair<Int, Int>>(), moves)
        assertNotNull(state.start("b"))
    }

    @Test fun `a change of the cards on screen cancels the drag`() {
        val state = list()
        val drag = state.start("a")
        state.drag(drag, Offset(0f, 230f))
        state.update(listOf("b", "c"), singleColumn = true)
        assertNull(state.dragging)
        state.end(drag, commit = true)
        val next = state.start("b")
        state.update(listOf("b", "c"), singleColumn = false)
        assertNull(state.dragging)
        state.end(next, commit = true)
        assertEquals(emptyList<Pair<Int, Int>>(), moves)
    }

    @Test fun `the list scrolls only while the held card's own slot is on screen`() {
        val state = list()
        state.viewport = Rect(0f, 0f, 200f, 250f)
        val drag = state.start("a")
        state.drag(drag, Offset(0f, 200f))
        assertEquals(14f, state.edgeScroll(14f))
        state.scrolled(14f)
        assertEquals(Offset(0f, 214f), state.offset)
        // Scrolled almost out of view: the card is still past the bottom edge, but the list stops.
        state.slots["a"] = Rect(0f, -95f, 200f, 5f)
        state.drag(drag, Offset(0f, 100f))
        assertEquals(0f, state.edgeScroll(14f))
        state.end(drag, commit = false)
        assertEquals(0f, state.edgeScroll(14f))
    }
}
