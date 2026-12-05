package com.tajchert.trefoil.ui.pr

import com.tajchert.trefoil.core.model.DiffChange
import com.tajchert.trefoil.core.model.DiffDocument
import com.tajchert.trefoil.core.model.DiffFile
import com.tajchert.trefoil.core.model.DiffLineKind
import com.tajchert.trefoil.core.model.DiffRow
import com.tajchert.trefoil.core.model.PrDiffPage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PrFilesLoaderTest {
    /** One-file page whose single added line is [text]. */
    private fun doc(path: String, text: String) = DiffDocument(
        files = listOf(DiffFile(0, path, change = DiffChange.Modified, additions = 1, deletions = 0, firstRowIndex = 0, endRowIndex = 2, lineCount = 1)),
        rows = listOf(DiffRow.FileHeader(0, 0), DiffRow.Line(1, 0, DiffLineKind.Add, null, 1, text)),
    )

    private fun page(path: String, text: String, next: String?) = PrDiffPage(doc(path, text), next, truncated = false)

    private class Fake(val pages: MutableMap<String?, PrDiffPage>) {
        val reads = mutableListOf<String?>()
        var failFirst = false
        suspend fun load(cursor: String?): PrDiffPage {
            reads += cursor
            if (cursor == null && failFirst) error("offline")
            return pages.getValue(cursor)
        }
    }

    private fun TestScope.loader(fake: Fake) = PrFilesLoader(CoroutineScope(StandardTestDispatcher(testScheduler))) { fake.load(it) }

    private fun paths(l: PrFilesLoader) = l.state.document?.files?.map { it.path }

    private fun oldRevision() = mutableMapOf<String?, PrDiffPage>(
        null to page("a1", "x", "2"), "2" to page("a2", "y", "3"), "3" to page("a3", "z", null),
    )

    private suspend fun TestScope.loadTwoPages(l: PrFilesLoader) {
        l.ensure(); advanceUntilIdle(); l.loadMore(); advanceUntilIdle()
        assertEquals(listOf("a1", "a2"), paths(l))
    }

    @Test fun stalePageOneChangedRestartsWithTheNewFirstPage() = runTest {
        val fake = Fake(oldRevision()); val l = loader(fake)
        loadTwoPages(l)
        fake.pages[null] = page("b1", "new", "2"); fake.pages["3"] = page("b3", "bz", null)
        l.markStale(); l.loadMore(); advanceUntilIdle()
        assertEquals(listOf("b1"), paths(l))
        assertEquals("2", l.state.nextCursor)
        assertNull(l.state.error)
        assertEquals(listOf(null, "2", null), fake.reads) // restart read page one only; the next page was not fetched
        l.loadMore(); advanceUntilIdle() // no longer stale: continues from the new cursor
        assertEquals(listOf(null, "2", null, "2"), fake.reads)
    }

    @Test fun stalePageOneUnchangedAppendsTheNextPage() = runTest {
        val fake = Fake(oldRevision()); val l = loader(fake)
        l.ensure(); advanceUntilIdle()
        fake.reads.clear()
        l.markStale(); l.loadMore(); advanceUntilIdle()
        assertEquals(listOf(null, "2"), fake.reads)
        assertEquals(listOf("a1", "a2"), paths(l))
        l.loadMore(); advanceUntilIdle()
        assertEquals(listOf(null, "2", "3"), fake.reads) // flag cleared: no second page-one read
        assertEquals(listOf("a1", "a2", "a3"), paths(l))
    }

    @Test fun notStaleLoadMoreDoesNotReadPageOneAgain() = runTest {
        val fake = Fake(oldRevision()); val l = loader(fake)
        loadTwoPages(l)
        assertEquals(listOf(null, "2"), fake.reads)
    }

    @Test fun markStaleIsANoOpBeforeTheFirstPageAndAfterTheLast() = runTest {
        val fake = Fake(mutableMapOf(null to page("a1", "x", null))); val l = loader(fake)
        l.markStale(); l.ensure(); advanceUntilIdle()
        l.markStale(); l.loadMore(); advanceUntilIdle()
        assertEquals(listOf<String?>(null), fake.reads)
    }

    @Test fun stalePageOneFailureKeepsPagesSetsErrorAndRetryChecksAgain() = runTest {
        val fake = Fake(oldRevision()); val l = loader(fake)
        loadTwoPages(l)
        fake.failFirst = true
        l.markStale(); l.loadMore(); advanceUntilIdle()
        assertEquals(listOf("a1", "a2"), paths(l))
        assertNotNull(l.state.error)
        assertEquals("3", l.state.nextCursor)
        assertFalse(l.state.loading)
        fake.failFirst = false
        fake.pages[null] = page("b1", "new", "2")
        l.retry(); advanceUntilIdle()
        assertEquals(listOf("b1"), paths(l)) // still stale, so the retry read page one again and found the change
        assertNull(l.state.error)
        assertEquals("2", l.state.nextCursor)
        assertTrue(fake.reads.last() == null)
    }

    @Test fun cancelStillStopsAStaleRead() = runTest {
        val fake = Fake(oldRevision()); val l = loader(fake)
        loadTwoPages(l)
        l.markStale(); l.loadMore(); l.cancel(); advanceUntilIdle()
        assertFalse(l.state.loading)
        assertEquals(listOf("a1", "a2"), paths(l))
    }
}
