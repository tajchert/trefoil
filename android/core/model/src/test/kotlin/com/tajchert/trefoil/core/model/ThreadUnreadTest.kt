package com.tajchert.trefoil.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThreadUnreadTest {
    private val done = ThreadSummary("t", "p", "T", latestRunCompletedAt = "2026-11-12T10:00:00.000Z", lastVisitedAt = "2026-11-12T10:00:00.000Z")

    @Test fun unreadWhenTheRunEndedAfterTheLastVisit() {
        assertFalse(done.hasUnseenCompletion())
        val unread = done.copy(lastVisitedAt = "2026-11-12T09:59:59.999Z")
        assertTrue(unread.hasUnseenCompletion())
        assertFalse("no recorded visit", unread.copy(lastVisitedAt = null).hasUnseenCompletion())
        assertFalse(unread.copy(status = "interrupted").hasUnseenCompletion())
        assertFalse(unread.copy(status = "cancelled").hasUnseenCompletion())
        assertFalse(unread.copy(latestRunQuiet = true).hasUnseenCompletion())
        assertTrue("an unreadable visit is unseen", done.copy(lastVisitedAt = "soon").hasUnseenCompletion())
        assertFalse("never visited on a current server", done.copy(lastVisitedAt = null, lastVisitedAtPresent = true).hasUnseenCompletion())
    }

    @Test fun aQuietCheckLeavesTheResultBeforeItUnread() {
        val quiet = done.copy(latestRunCompletedAt = "2026-11-12T12:00:00.000Z", latestRunQuiet = true)
        assertFalse("an older server names no earlier result", quiet.hasUnseenCompletion())
        assertTrue(quiet.copy(lastResultAt = "2026-11-12T11:00:00.000Z").hasUnseenCompletion())
        assertEquals("the visit covers the report, not the quiet run", "2026-11-12T11:00:00.000Z", quiet.copy(lastResultAt = "2026-11-12T11:00:00.000Z").resultCompletedAt)
        assertFalse("already seen", quiet.copy(lastResultAt = "2026-11-12T09:00:00.000Z").hasUnseenCompletion())
        assertFalse(quiet.copy(lastResultAt = "2026-11-12T11:00:00.000Z", status = "interrupted").hasUnseenCompletion())
        assertFalse("the quiet run has nothing to mark", quiet.copy(lastResultAt = "2026-11-12T11:00:00.000Z").canMarkUnread())
        assertFalse("read only while the latest run is quiet", done.copy(lastResultAt = "2026-11-12T11:00:00.000Z").hasUnseenCompletion())
    }

    @Test fun aPermissionDenialIsUnseenUntilTheThreadIsOpenedAfterTheRun() {
        assertFalse(done.copy(lastVisitedAt = null).hasUnseenPermissionDenial())
        val denied = done.copy(latestRunPermissionDenied = true)
        assertFalse("visited as it ended", denied.hasUnseenPermissionDenial())
        assertFalse(denied.copy(lastVisitedAt = "2026-11-12T12:00:00.000Z").hasUnseenPermissionDenial())
        assertTrue(denied.copy(lastVisitedAt = "2026-11-12T09:00:00.000Z").hasUnseenPermissionDenial())
        assertTrue("never visited", denied.copy(lastVisitedAt = null).hasUnseenPermissionDenial())
        assertTrue(denied.copy(lastVisitedAt = "soon").hasUnseenPermissionDenial())
        assertTrue(denied.copy(latestRunCompletedAt = null).hasUnseenPermissionDenial())
    }

    @Test fun aFailedOrUnseenDeniedRunIsNotParkedOnBackgroundWork() {
        val held = done.copy(completionHeldBackgroundWork = true)
        assertTrue(held.parkedOnBackgroundWork)
        assertFalse(held.copy(status = "failed").parkedOnBackgroundWork)
        val denied = held.copy(latestRunPermissionDenied = true)
        assertFalse(denied.copy(lastVisitedAt = null).parkedOnBackgroundWork)
        assertFalse(denied.copy(lastVisitedAt = "2026-11-12T09:00:00.000Z").parkedOnBackgroundWork)
        assertTrue("seen", denied.parkedOnBackgroundWork)
    }

    @Test fun aNullVisitStillTellsACurrentServerFromAnOlderOne() {
        assertTrue(done.tracksVisits)
        assertTrue(done.copy(lastVisitedAt = null, lastVisitedAtPresent = true).tracksVisits)
        assertFalse(done.copy(lastVisitedAt = null).tracksVisits)
    }

    @Test fun markUnreadNeedsAFinishedRunAndAnIdleThread() {
        assertTrue(done.canMarkUnread())
        assertFalse(done.copy(latestRunCompletedAt = null).canMarkUnread())
        assertFalse(done.copy(latestRunQuiet = true).canMarkUnread())
        assertFalse(done.copy(status = "cancelled").canMarkUnread())
        assertFalse(done.copy(activityRunStatus = "running").canMarkUnread())
        assertFalse(done.copy(activityRunStatus = "queued", activeRunId = "r").canMarkUnread())
        assertTrue(done.copy(activityRunStatus = "queued").canMarkUnread())
    }
}
