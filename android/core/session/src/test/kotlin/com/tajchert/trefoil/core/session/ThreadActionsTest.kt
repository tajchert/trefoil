package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.protocol.string
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ThreadActionsTest {
    @Test fun newPinSortsBeforeExistingPins() {
        assertEquals("n", pinOrderKeyBefore(null))
        for (key in listOf("n", "b", "ab", "aaab", "abc", "z")) {
            val before = pinOrderKeyBefore(key)!!
            assertTrue("$before before $key", before < key)
        }
        assertNull(pinOrderKeyBefore("a0"))
    }
    @Test fun commandsUseCapturedTargetAndExactFields() {
        val target = ThreadTarget("env", "row")
        assertEquals("row", threadActionCommand(target, ThreadAction.Unsettle, null, "c").string("threadId"))
        assertEquals("user", threadActionCommand(target, ThreadAction.Wake, null, "c").string("reason"))
        assertEquals("thread.metadata.update", threadActionCommand(target, ThreadAction.Rename, "  New  ", "c").string("type"))
        assertEquals("New", threadActionCommand(target, ThreadAction.Rename, "  New  ", "c").string("title"))
        assertFalse(threadActionCommand(target, ThreadAction.Pin, null, "c").containsKey("orderKey"))
        assertEquals("thread.unpin", threadActionCommand(target, ThreadAction.Unpin, null, "c").string("type"))
        assertEquals("thread.settle", threadActionCommand(target, ThreadAction.Settle, null, "c").string("type"))
        assertEquals("a0", threadActionCommand(target, ThreadAction.Pin, "a0", "c").string("orderKey"))
        assertEquals("2099-01-01T00:00:00Z", threadActionCommand(target, ThreadAction.Snooze, "2099-01-01T00:00:00Z", "c").string("snoozedUntil"))
    }
    @Test fun markUnreadSendsOnlyTheThread() {
        val command = threadActionCommand(ThreadTarget("env", "row"), ThreadAction.MarkUnread, null, "c")
        assertEquals("thread.mark-unread", command.string("type"))
        assertEquals(setOf("commandId", "threadId", "type"), command.keys)
    }
    @Test fun visitFieldsParseAndPatch() {
        val row = threadSummary(Json.parseToJsonElement("""{"id":"row","projectId":"p","title":"T","status":"idle","latestRunCompletedAt":"2026-11-12T10:00:00.000Z","lastVisitedAt":"2026-11-12T09:59:59.999Z"}""").jsonObject)
        assertTrue(row.hasUnseenCompletion())
        val visited = applyThreadSummaryPatch(row, Json.parseToJsonElement("""{"lastVisitedAt":"2026-11-12T10:00:00.000Z"}""").jsonObject)
        assertFalse(visited.hasUnseenCompletion())
        val quiet = applyThreadSummaryPatch(row, Json.parseToJsonElement("""{"latestRunQuiet":true}""").jsonObject)
        assertFalse(quiet.hasUnseenCompletion())
        val quietAfterReport = applyThreadSummaryPatch(quiet, Json.parseToJsonElement("""{"lastResultAt":"2026-11-12T10:00:00.000Z"}""").jsonObject)
        assertTrue(quietAfterReport.hasUnseenCompletion())
        assertTrue("An omitted key keeps the result", applyThreadSummaryPatch(quietAfterReport, Json.parseToJsonElement("""{"title":"U"}""").jsonObject).hasUnseenCompletion())
        assertFalse(applyThreadSummaryPatch(quietAfterReport, Json.parseToJsonElement("""{"lastResultAt":null}""").jsonObject).hasUnseenCompletion())
        assertEquals("2026-11-12T10:00:00.000Z", threadSummary(Json.parseToJsonElement("""{"id":"row","projectId":"p","title":"T","status":"idle","lastResultAt":"2026-11-12T10:00:00.000Z"}""").jsonObject).lastResultAt)
        // A current server sends null until the first visit; an older one leaves the key out.
        val older = threadSummary(Json.parseToJsonElement("""{"id":"row","projectId":"p","title":"T","status":"idle"}""").jsonObject)
        assertFalse(older.tracksVisits)
        assertTrue(applyThreadSummaryPatch(older, Json.parseToJsonElement("""{"lastVisitedAt":null}""").jsonObject).tracksVisits)
        assertTrue(threadSummary(Json.parseToJsonElement("""{"id":"row","projectId":"p","title":"T","status":"idle","lastVisitedAt":null}""").jsonObject).tracksVisits)
    }
    @Test fun permissionDenialParsesAndPatches() {
        fun json(text: String) = Json.parseToJsonElement(text).jsonObject
        assertFalse(threadSummary(json("""{"id":"row","projectId":"p","title":"T"}""")).latestRunPermissionDenied)
        val denied = threadSummary(json("""{"id":"row","projectId":"p","title":"T","latestRunPermissionDenied":true}"""))
        assertTrue(denied.latestRunPermissionDenied)
        assertTrue("An omitted key keeps it", applyThreadSummaryPatch(denied, json("""{"title":"U"}""")).latestRunPermissionDenied)
        assertFalse(applyThreadSummaryPatch(denied, json("""{"latestRunPermissionDenied":false}""")).latestRunPermissionDenied)
    }
    @Test fun indefiniteSnoozeUsesT3SentinelAndLabelsInfinity() {
        val target = ThreadTarget("env", "row")
        assertEquals("9999-12-31T23:59:59.000Z", INDEFINITE_SNOOZE_UNTIL)
        assertEquals(INDEFINITE_SNOOZE_UNTIL, threadActionCommand(target, ThreadAction.Snooze, INDEFINITE_SNOOZE_UNTIL, "c").string("snoozedUntil"))
        assertTrue(isIndefiniteSnooze(INDEFINITE_SNOOZE_UNTIL))
        assertTrue(isIndefiniteSnooze("9999-12-31T23:59:59Z"))
        assertFalse(isIndefiniteSnooze("9999-12-31T23:59:58Z"))
        assertFalse(isIndefiniteSnooze("2099-01-01T00:00:00Z"))
        assertFalse(isIndefiniteSnooze(null))
        assertFalse(isIndefiniteSnooze("soon"))
        assertEquals("∞", indefiniteSnoozeLabel(INDEFINITE_SNOOZE_UNTIL))
        assertNull(indefiniteSnoozeLabel("2099-01-01T00:00:00Z"))
        val row = ThreadSummary("row", "p", "T", snoozedUntil = INDEFINITE_SNOOZE_UNTIL)
        assertEquals("a settled indefinite snooze is restored on undo", ThreadAction.Snooze, settlementUndoSteps(row).last().first)
    }
    @Test fun settlementUndoRestoresPinBeforeSnooze() {
        val row = ThreadSummary("row", "p", "T", pinnedAt = "now", pinOrderKey = "a0", snoozedUntil = "2099-01-01T00:00:00Z")
        assertEquals(listOf(ThreadAction.Unsettle, ThreadAction.Pin, ThreadAction.Snooze), settlementUndoSteps(row).map { it.first })
        assertEquals("a0", settlementUndoSteps(row)[1].second)
    }
    @Test fun snoozeRejectsApprovalsChildrenAndStartingTurns() {
        val row = ThreadSummary("row", "p", "T")
        assertTrue(canSnoozeThread(row))
        assertTrue(canSnoozeThread(row.copy(pendingRequestKind = "user_input")))
        assertTrue(canSnoozeThread(row.copy(backgroundWorkNeedsUserAction = true)))
        assertFalse(canSnoozeThread(row.copy(pendingRequestKind = "approval")))
        assertFalse(canSnoozeThread(row.copy(pendingChildRequestKind = "user_input")))
        assertFalse(canSnoozeThread(row.copy(status = "starting")))
    }
}
