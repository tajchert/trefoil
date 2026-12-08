package com.tajchert.trefoil.ui.pr

import com.tajchert.trefoil.core.model.ClientState
import com.tajchert.trefoil.core.model.ConnectionStatus
import com.tajchert.trefoil.core.model.DiffRow
import com.tajchert.trefoil.core.model.PrFilesViewed
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PullRequestViewedTest {
    private fun doc(vararg paths: String) = paths.fold(com.tajchert.trefoil.core.model.DiffDocument.Empty) { base, path ->
        appendDiffPage(base, com.tajchert.trefoil.core.model.DiffDocument(
            files = listOf(com.tajchert.trefoil.core.model.DiffFile(0, path, change = com.tajchert.trefoil.core.model.DiffChange.Modified, additions = 1, deletions = 0, firstRowIndex = 0, endRowIndex = 2)),
            rows = listOf(DiffRow.FileHeader(0, 0), DiffRow.Hunk(1, 0, "@@ -1 +1 @@")),
        ))
    }

    @Test fun hidingViewedFilesRenumbersTheRest() {
        val shown = hideViewedFiles(doc("a", "b", "c"), setOf("b"))
        assertEquals(listOf("a", "c"), shown.files.map { it.path })
        assertEquals(listOf(0, 1), shown.files.map { it.index })
        assertEquals(listOf(0 to 2, 2 to 4), shown.files.map { it.firstRowIndex to it.endRowIndex })
        assertEquals(listOf(0, 0, 1, 1), shown.rows.map { it.fileIndex })
        assertEquals(listOf(0L, 1L, 4L, 5L), shown.rows.map { it.id })
    }

    @Test fun hidingNothingKeepsTheSameDocumentAndHidingEverythingEmptiesIt() {
        val document = doc("a", "b")
        assertSame(document, hideViewedFiles(document, emptySet()))
        assertSame(document, hideViewedFiles(document, setOf("elsewhere")))
        val none = hideViewedFiles(document, setOf("a", "b"))
        assertTrue(none.files.isEmpty() && none.rows.isEmpty())
    }

    private class Fixture(val scope: kotlinx.coroutines.CoroutineScope, supported: Boolean = true) {
        var reads = 0
        val sets = mutableListOf<Pair<String, Boolean>>()
        var viewed = setOf("a")
        var dismissed = emptySet<String>()
        var readGate: CompletableDeferred<Unit>? = null
        var readFailure: Exception? = null
        var setFailure: Exception? = null
        var gate: CompletableDeferred<Unit>? = null
        val loader = PrViewedLoader(
            scope, supported,
            load = { reads++; readGate?.await(); readFailure?.let { throw it }; PrFilesViewed(viewed, dismissed = dismissed) },
            set = { path, on -> sets += path to on; gate?.await(); setFailure?.let { throw it } },
        )
    }

    private fun TestScope.fixture(supported: Boolean = true) = Fixture(CoroutineScopeOf(this), supported)
    @Suppress("FunctionName") private fun CoroutineScopeOf(test: TestScope) = kotlinx.coroutines.CoroutineScope(StandardTestDispatcher(test.testScheduler))

    @Test fun anUnsupportedServerNeverReadsOrOffersControls() = runTest {
        val f = fixture(supported = false)
        f.loader.ensure(); advanceUntilIdle()
        assertEquals(0, f.reads)
        assertFalse(f.loader.state.available)
    }

    @Test fun readsOnceThenToggleSendsOneMarkAndKeepsItOnSuccess() = runTest {
        val f = fixture()
        f.loader.ensure(); f.loader.ensure(); advanceUntilIdle()
        assertEquals(1, f.reads)
        assertTrue(f.loader.state.available && f.loader.state.isViewed("a") && !f.loader.state.isViewed("b"))
        f.loader.toggle("b"); advanceUntilIdle()
        assertEquals(listOf("b" to true), f.sets)
        assertTrue(f.loader.state.isViewed("b")); assertTrue(f.loader.state.pending.isEmpty())
        f.loader.toggle("a"); advanceUntilIdle()
        assertEquals(listOf("b" to true, "a" to false), f.sets)
        assertEquals(setOf("b"), f.loader.state.shown)
    }

    @Test fun aMarkInFlightShowsAsAppliedAndASecondTapIsDroppedNotResent() = runTest {
        val f = fixture(); f.gate = CompletableDeferred()
        f.loader.ensure(); advanceUntilIdle()
        f.loader.toggle("b"); advanceUntilIdle()
        assertTrue(f.loader.state.isViewed("b"))
        f.loader.toggle("b"); advanceUntilIdle()
        assertEquals(1, f.sets.size)
        f.gate!!.complete(Unit); advanceUntilIdle()
        assertEquals(1, f.sets.size)
        assertTrue(f.loader.state.isViewed("b"))
    }

    @Test fun aFailedMarkRevertsShowsTheNoticeAndReadsAgainWithoutResending() = runTest {
        val f = fixture()
        f.loader.ensure(); advanceUntilIdle()
        f.setFailure = IllegalStateException("Could not update this file")
        f.loader.toggle("b"); advanceUntilIdle()
        assertFalse(f.loader.state.isViewed("b"))
        assertEquals("Could not update this file", f.loader.state.error)
        assertEquals(1, f.sets.size)
        assertEquals(2, f.reads)
    }

    @Test fun refreshReadsTheMarksAgainOnlyOnceLoadedAndKeepsThemOnAFailedRead() = runTest {
        val f = fixture()
        f.loader.refresh(); advanceUntilIdle()
        assertEquals("nothing to refresh before the first read", 0, f.reads)
        f.loader.ensure(); advanceUntilIdle()
        f.viewed = setOf("a", "c")
        f.loader.refresh(); advanceUntilIdle()
        assertEquals(2, f.reads)
        assertTrue(f.loader.state.isViewed("c"))
        f.readFailure = IllegalStateException("offline")
        f.loader.refresh(); advanceUntilIdle()
        assertTrue(f.loader.state.available && f.loader.state.isViewed("c"))
        assertEquals(null, f.loader.state.error)
    }

    @Test fun marksAreOnlyOfferedToASessionThatCanWriteSourceControl() {
        val writer = ClientState(
            connection = ConnectionStatus.Connected, canWrite = true, canWriteSourceControl = true, pullRequestsSupported = true,
        )
        assertTrue(canMarkViewedFiles(writer))
        assertFalse(canMarkViewedFiles(writer.copy(canWriteSourceControl = false)))
        assertFalse(canMarkViewedFiles(writer.copy(canWrite = false)))
        assertFalse(canMarkViewedFiles(writer.copy(pullRequestsSupported = false)))
        assertFalse(canMarkViewedFiles(writer.copy(connection = ConnectionStatus.Reconnecting)))
    }

    @Test fun aFailedFirstReadKeepsControlsOffWithANoticeAndRetriesOnTheNextEnsure() = runTest {
        val f = fixture()
        f.readFailure = IllegalStateException("x")
        f.loader.ensure(); advanceUntilIdle()
        assertFalse(f.loader.state.available)
        assertEquals(PR_VIEWED_READ_ERROR, f.loader.state.error)
        f.loader.toggle("b"); advanceUntilIdle()
        assertTrue(f.sets.isEmpty())
        f.readFailure = null
        f.loader.ensure(); advanceUntilIdle()
        assertTrue(f.loader.state.available)
        assertEquals(null, f.loader.state.error)
    }

    @Test fun dismissedFilesAreTrackedAsChangedAndNeverHiddenOrCountedAsViewed() = runTest {
        val f = fixture()
        f.viewed = setOf("a")
        f.dismissed = setOf("b")
        f.loader.ensure(); advanceUntilIdle()
        assertTrue(f.loader.state.isViewed("a"))
        assertFalse(f.loader.state.isViewed("b"))
        assertTrue(f.loader.state.isDismissed("b"))

        val filter = filterViewedFilePaths(doc("a", "b", "c", "d"), f.loader.state, keptPaths = setOf("d"))
        assertEquals(1, filter.viewedCount)
        assertEquals(setOf("a"), filter.hiddenPaths)

        // Marking a changed file viewed clears its dismissed state; a later push that dismisses "a" shows it again.
        f.loader.toggle("b"); advanceUntilIdle()
        assertTrue(f.loader.state.isViewed("b"))
        assertFalse(f.loader.state.isDismissed("b"))
        f.viewed = setOf("b")
        f.dismissed = setOf("a")
        f.loader.refresh(); advanceUntilIdle()
        assertFalse(f.loader.state.isViewed("a"))
        assertTrue(f.loader.state.isDismissed("a"))
        val afterPush = filterViewedFilePaths(doc("a", "b", "c"), f.loader.state)
        assertEquals(1, afterPush.viewedCount)
        assertEquals(setOf("b"), afterPush.hiddenPaths)
    }

    @Test fun keptPathsAreExcludedFromHiddenPathsWhileStillCountedAsViewed() {
        val state = PrViewedState(supported = true, loaded = true, viewed = setOf("a", "b"), dismissed = setOf("c"))
        val filter = filterViewedFilePaths(doc("a", "b", "c", "d"), state, keptPaths = setOf("b"))
        assertEquals(2, filter.viewedCount)
        assertEquals(setOf("a"), filter.hiddenPaths)
    }

    @Test fun staleRefreshDoesNotOverwriteACompletedToggle() = runTest {
        val f = fixture()
        f.loader.ensure(); advanceUntilIdle()
        f.readGate = CompletableDeferred()
        f.loader.refresh(); runCurrent() // refresh in flight with stale f.viewed = setOf("a")
        f.loader.toggle("b"); advanceUntilIdle()
        assertTrue(f.loader.state.isViewed("b"))
        f.readGate!!.complete(Unit); advanceUntilIdle()
        assertTrue(f.loader.state.isViewed("b"))
    }

    @Test fun toggleFailingDuringRefreshTriggersPostFailureRecoveryRead() = runTest {
        val f = fixture()
        f.loader.ensure(); advanceUntilIdle()
        val refreshGate = CompletableDeferred<Unit>()
        f.readGate = refreshGate
        f.loader.refresh(); runCurrent()
        assertEquals(2, f.reads)

        // Toggle fails while the pre-toggle refresh is in flight; the server actually persisted the mark.
        f.setFailure = IllegalStateException("timeout")
        f.loader.toggle("b"); advanceUntilIdle()
        assertFalse(f.loader.state.isViewed("b"))
        assertEquals("timeout", f.loader.state.error)
        assertEquals(2, f.reads)

        // Unblock the pre-toggle refresh with pre-toggle data; the chained recovery read starts afterwards and fetches post-failure state.
        val recoveryGate = CompletableDeferred<Unit>()
        f.readGate = recoveryGate
        refreshGate.complete(Unit)
        runCurrent()
        assertEquals(3, f.reads)
        assertFalse(f.loader.state.isViewed("b"))

        f.viewed = setOf("a", "b")
        recoveryGate.complete(Unit)
        advanceUntilIdle()
        assertTrue(f.loader.state.isViewed("b"))
        assertEquals("timeout", f.loader.state.error)
    }

    @Test fun recoveryReadRacingAConcurrentTogglePreservesTheConcurrentToggleAndReconcilesTheFailedPath() = runTest {
        val f = fixture()
        f.dismissed = setOf("d")
        f.loader.ensure(); advanceUntilIdle()

        // Fail "b" to start a recovery read that suspends before seeing the concurrent toggles on "c" and "d".
        val recoveryGate = CompletableDeferred<Unit>()
        f.setFailure = IllegalStateException("timeout")
        f.readGate = recoveryGate
        f.loader.toggle("b"); runCurrent()
        assertEquals(2, f.reads)

        // Concurrent toggles on "c" and dismissed "d" succeed while the recovery read is still in flight.
        f.setFailure = null
        f.loader.toggle("c"); f.loader.toggle("d"); advanceUntilIdle()
        assertTrue(f.loader.state.isViewed("c"))
        assertTrue(f.loader.state.isViewed("d"))
        assertFalse(f.loader.state.isDismissed("d"))

        // Recovery read finishes with host state that knows "b" landed, but predates "c" and "d".
        f.viewed = setOf("a", "b")
        f.dismissed = setOf("d")
        recoveryGate.complete(Unit); advanceUntilIdle()
        assertTrue(f.loader.state.isViewed("b"))
        assertTrue(f.loader.state.isViewed("c"))
        assertTrue(f.loader.state.isViewed("d"))
        assertFalse(f.loader.state.isDismissed("d"))
    }

    @Test fun failedToggleOnDismissedPathRevertsToDismissedAndReconciles() = runTest {
        val f = fixture()
        f.viewed = emptySet()
        f.dismissed = setOf("b")
        f.loader.ensure(); advanceUntilIdle()
        assertTrue(f.loader.state.isDismissed("b"))

        val writeGate = CompletableDeferred<Unit>()
        val recoveryGate = CompletableDeferred<Unit>()
        f.gate = writeGate
        f.loader.toggle("b"); runCurrent()
        assertTrue(f.loader.state.isViewed("b"))
        assertFalse(f.loader.state.isDismissed("b"))

        f.setFailure = IllegalStateException("rejected")
        f.readGate = recoveryGate
        writeGate.complete(Unit); runCurrent()
        assertFalse(f.loader.state.isViewed("b"))
        assertTrue(f.loader.state.isDismissed("b"))
        assertEquals("rejected", f.loader.state.error)

        recoveryGate.complete(Unit); advanceUntilIdle()
        assertFalse(f.loader.state.isViewed("b"))
        assertTrue(f.loader.state.isDismissed("b"))
    }

    @Test fun cancelStopsStaleToggleFailureFromReading() = runTest {
        val f = fixture()
        f.loader.ensure(); advanceUntilIdle()
        val writeGate = CompletableDeferred<Unit>()
        f.gate = writeGate
        f.loader.toggle("b"); runCurrent()

        f.loader.cancel()
        f.setFailure = IllegalStateException("late failure")
        writeGate.complete(Unit); advanceUntilIdle()
        assertEquals(1, f.reads)
    }
}
