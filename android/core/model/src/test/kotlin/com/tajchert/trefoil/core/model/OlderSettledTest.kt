package com.tajchert.trefoil.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OlderSettledTest {
    private val before = "2026-11-01T00:00:00Z"
    private val cut = OlderSettledThreads(before, olderSettledMillis(before)!!, counts = mapOf("p1" to 3, "p2" to 2))

    private fun settled(id: String, at: String, projectId: String = "p1") =
        ThreadSummary(id, projectId, id, settledAt = at, settledOverride = "settled")

    @Test
    fun olderThreadsAreSettledListedTopLevelRowsBeforeTheCut() {
        val millis = olderSettledMillis(before)!!
        assertTrue(isOlderSettledThread(settled("a", "2026-10-01T00:00:00Z"), millis))
        assertFalse(isOlderSettledThread(settled("b", "2026-11-02T00:00:00Z"), millis))
        assertFalse(isOlderSettledThread(settled("c", "2026-10-01T00:00:00Z").copy(settledOverride = null), millis))
        assertFalse(isOlderSettledThread(settled("d", "2026-10-01T00:00:00Z").copy(relationshipToParent = "subagent"), millis))
        assertFalse(isOlderSettledThread(settled("e", "not a time"), millis))
    }

    @Test
    fun unloadedSubtractsHeldOlderRowsPerScope() {
        val held = listOf(settled("a", "2026-10-01T00:00:00Z"), settled("b", "2026-11-05T00:00:00Z"), settled("c", "2026-10-02T00:00:00Z", "p2").copy(archived = true))
        assertEquals(2, cut.unloaded("p1", held))
        assertEquals(2, cut.unloaded("p2", held))
        assertEquals(4, cut.unloaded(null, held))
        assertEquals(0, cut.unloaded("p3", held))
        assertTrue(cut.canLoadMore("p1", held))
        assertFalse(cut.canLoadMore("p3", held))
    }

    @Test
    fun anExhaustedScopeHasNothingLeftAndAFailedOneCanRetry() {
        val done = cut.copy(pages = mapOf("p1" to OlderSettledPages(frontier = null, loaded = 1)))
        assertEquals(0, done.unloaded("p1", emptyList()))
        assertFalse(done.canLoadMore("p1", emptyList()))
        val failed = cut.copy(pages = mapOf("p3" to OlderSettledPages(cut.frontier("p3"), OlderSettledStatus.Failed)))
        assertTrue(failed.canLoadMore("p3", emptyList()))
    }

    @Test
    fun settledShelfListsOnlyRowsAtOrAboveTheFrontier() {
        assertTrue(cut.listsSettled(settled("new", "2026-11-03T00:00:00Z"), "p1"))
        assertFalse(cut.listsSettled(settled("old", "2026-10-01T00:00:00Z"), "p1"))
        val frontier = OlderSettledCursor("2026-10-01T00:00:00Z", olderSettledMillis("2026-10-01T00:00:00Z")!!, "m")
        val paged = cut.copy(pages = mapOf("p1" to OlderSettledPages(frontier, loaded = 25)))
        assertTrue(paged.listsSettled(settled("a", "2026-10-01T00:00:00Z"), "p1"))
        assertTrue(paged.listsSettled(settled("m", "2026-10-01T00:00:00Z"), "p1"))
        assertFalse(paged.listsSettled(settled("z", "2026-10-01T00:00:00Z"), "p1"))
        assertFalse(paged.listsSettled(settled("older", "2026-09-01T00:00:00Z"), "p1"))
        // The every-project scope still stops at the cut: pages are per scope.
        assertFalse(paged.listsSettled(settled("older", "2026-10-01T00:00:00Z"), null))
        val all = cut.copy(pages = mapOf("p1" to OlderSettledPages(frontier = null)))
        assertTrue(all.listsSettled(settled("ancient", "2020-01-01T00:00:00Z"), "p1"))
    }

    @Test
    fun heldRowsBelowTheFrontierKeepLoadMoreEvenWhenCountsSayNothingIsLeft() {
        // The counts lag (or every older thread is already held): held rows below the cut still need a page to list.
        val held = listOf(settled("a", "2026-10-01T00:00:00Z"), settled("b", "2026-10-02T00:00:00Z"), settled("c", "2026-10-03T00:00:00Z"))
        assertEquals(0, cut.unloaded("p1", held))
        assertEquals(3, cut.hidden("p1", held))
        assertTrue(cut.canLoadMore("p1", held))
        val done = cut.copy(pages = mapOf("p1" to OlderSettledPages(frontier = null)))
        assertEquals(0, done.hidden("p1", held))
        assertFalse(done.canLoadMore("p1", held))
    }
}
