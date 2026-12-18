package com.tajchert.trefoil.core.model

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
