package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.protocol.obj
import com.tajchert.trefoil.core.protocol.objects
import com.tajchert.trefoil.core.protocol.string
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Local application of thread stream events and text deltas (T3 `orchestrationV2Projection.ts`), and their sequencing. */
class ThreadEventApplyTest {
    private fun obj(text: String) = Json.parseToJsonElement(text).jsonObject

    private fun item(id: String, ordinal: Int, text: String = "", streaming: Boolean = false, status: String = "completed", runId: String? = null, type: String = "assistant_message", extra: String = "") =
        """{"id":"$id","type":"$type","threadId":"t","runId":${runId?.let { "\"$it\"" } ?: "null"},"nodeId":null,"messageId":"m-$id","text":"$text","ordinal":$ordinal,"status":"$status","streaming":$streaming$extra}"""

    private fun row(position: Int, item: String) = """{"position":$position,"visibility":"local","sourceThreadId":"t","sourceItemId":"${obj(item).string("id")}","item":$item}"""

    /** A projection holding items a (ordinal 1, done) and b (ordinal 2, streaming "Hel"), and message m-b streaming "Hel". */
    private fun projection(runs: String = "[]"): JsonObject {
        val a = item("a", 1, "Done")
        val b = item("b", 2, "Hel", streaming = true, status = "running")
        return obj(
            """{"thread":{"id":"t","title":"T"},"updatedAt":"2026-01-01T00:00:00Z","runs":$runs,"attempts":[],
            "messages":[{"id":"m-b","role":"assistant","text":"Hel","streaming":true}],"plans":[],
            "turnItems":[$a,$b],"visibleTurnItems":[${row(0, a)},${row(1, b)}]}""",
        )
    }

    private fun event(type: String, payload: String, threadId: String = "t") =
        obj("""{"type":"$type","threadId":"$threadId","occurredAt":"2026-01-02T00:00:00Z","payload":$payload}""")

    private fun rowIds(projection: JsonObject) = projection.objects("visibleTurnItems").map { it.string("sourceItemId") }
    private fun positions(projection: JsonObject) = projection.objects("visibleTurnItems").map { it["position"].toString().toInt() }
    private fun itemText(projection: JsonObject, id: String) = projection.objects("turnItems").single { it.string("id") == id }.string("text")

    @Test fun messageDeltaAppendsToTheMessageAndItsMirrorItem() {
        val next = ThreadEventApply.applyTextDelta(projection(),
            obj("""{"kind":"text-delta","sequence":5,"target":"message","id":"m-b","mirrorItemId":"b","offset":3,"chunk":"lo","occurredAt":"2026-01-02T00:00:00Z"}"""))!!
        assertEquals("Hello", next.objects("messages").single().string("text"))
        assertEquals("Hello", itemText(next, "b"))
        assertEquals("Hello", next.objects("visibleTurnItems")[1].obj("item").string("text"))
        assertEquals("2026-01-02T00:00:00Z", next.string("updatedAt"))
        assertEquals(listOf(0, 1), positions(next))
    }

    @Test fun doneDeltaSettlesTheItem() {
        val next = ThreadEventApply.applyTextDelta(projection(),
            obj("""{"kind":"text-delta","sequence":5,"target":"turn-item","id":"b","offset":3,"chunk":"lo","occurredAt":"2026-01-02T00:00:00Z","updatedAt":"2026-01-02T00:00:01Z","done":true}"""))!!
        val b = next.objects("turnItems").single { it.string("id") == "b" }
        assertEquals("Hello", b.string("text"))
        assertEquals("completed", b.string("status"))
        assertEquals(JsonPrimitive(false), b["streaming"])
        assertEquals("2026-01-02T00:00:01Z", b.string("completedAt"))
    }

    @Test fun mismatchedDeltasAreNotApplied() {
        val p = projection()
        fun delta(body: String) = ThreadEventApply.applyTextDelta(p, obj("""{"kind":"text-delta","sequence":5,"occurredAt":"2026-01-02T00:00:00Z",$body}"""))
        assertNull("offset behind", delta(""""target":"turn-item","id":"b","offset":2,"chunk":"lo""""))
        assertNull("offset ahead", delta(""""target":"turn-item","id":"b","offset":4,"chunk":"lo""""))
        assertNull("not streaming", delta(""""target":"turn-item","id":"a","offset":4,"chunk":"!""""))
        assertNull("unknown item", delta(""""target":"turn-item","id":"zz","offset":0,"chunk":"!""""))
        assertNull("mirror of another message", delta(""""target":"message","id":"m-b","mirrorItemId":"a","offset":3,"chunk":"lo""""))
        assertNull("unknown target", delta(""""target":"future","id":"b","offset":3,"chunk":"lo""""))
    }

    @Test fun planDeltaAppendsMarkdown() {
        val p = obj(
            """{"thread":{"id":"t"},"plans":[{"id":"p1","kind":"proposed_plan","status":"draft","markdown":"# Pl"}],"turnItems":[
            {"id":"pi","type":"proposed_plan","threadId":"t","runId":null,"planId":"p1","markdown":"# Pl","ordinal":1,"status":"running","streaming":true}],"visibleTurnItems":[]}""",
        )
        val next = ThreadEventApply.applyTextDelta(p, obj("""{"kind":"text-delta","sequence":2,"target":"plan","id":"p1","mirrorItemId":"pi","offset":4,"chunk":"an","occurredAt":"2026-01-02T00:00:00Z"}"""))!!
        assertEquals("# Plan", next.objects("plans").single().string("markdown"))
        assertEquals("# Plan", next.objects("turnItems").single().string("markdown"))
        assertEquals(listOf("pi"), rowIds(next))
    }

    @Test fun turnItemUpdatesInsertInOrdinalOrderAndReplaceInPlace() {
        val inserted = ThreadEventApply.applyEvent(projection(), event("turn-item.updated", item("between", 2, "x").replace("\"ordinal\":2", "\"ordinal\":1")))!!
        // Same ordinal as a: ordered by id after it ("a" < "between").
        assertEquals(listOf("a", "between", "b"), rowIds(inserted))
        assertEquals(listOf(0, 1, 2), positions(inserted))
        val replaced = ThreadEventApply.applyEvent(inserted, event("turn-item.updated", item("b", 2, "Hello world")))!!
        assertEquals(listOf("a", "between", "b"), rowIds(replaced))
        assertEquals("Hello world", itemText(replaced, "b"))
    }

    @Test fun partialTimelineDropsItemsOlderThanTheWindow() {
        val options = ThreadEventApply.Options(partialTimeline = true, latestLocalTurnOrdinal = null)
        val older = ThreadEventApply.applyEvent(projection(), event("turn-item.updated", item("old", 0, "x")), options)!!
        assertEquals(listOf("a", "b"), rowIds(older))
        assertFalse(older.objects("turnItems").any { it.string("id") == "old" })
        val newer = ThreadEventApply.applyEvent(projection(), event("turn-item.updated", item("new", 3, "x")), options)!!
        assertEquals(listOf("a", "b", "new"), rowIds(newer))
    }

    @Test fun queuedUserItemAppearsWhenItsRunLeavesTheQueue() {
        val queued = """{"id":"r1","status":"queued","startedAt":null}"""
        val user = item("u", 3, "Later", type = "user_message", runId = "r1", extra = ""","inputIntent":"queued_turn"""")
        val hidden = ThreadEventApply.applyEvent(projection("[$queued]"), event("turn-item.updated", user))!!
        assertEquals(listOf("a", "b"), rowIds(hidden))
        val started = ThreadEventApply.applyEvent(hidden, event("run.updated", """{"id":"r1","status":"running","startedAt":"2026-01-02T00:00:00Z"}"""))!!
        assertEquals(listOf("a", "b", "u"), rowIds(started))
    }

    @Test fun runUpdateKeepsItsOutputAndRolledBackRunsHideTheirItems() {
        val withOutput = projection("""[{"id":"r1","status":"completed","output":{"text":"kept"}}]""")
        val next = ThreadEventApply.applyEvent(withOutput, event("run.updated", """{"id":"r1","status":"completed"}"""))!!
        assertEquals("kept", next.objects("runs").single().obj("output").string("text"))
        val owned = ThreadEventApply.applyEvent(projection("""[{"id":"r2","status":"completed"}]"""), event("turn-item.updated", item("c", 3, "x", runId = "r2")))!!
        assertEquals(listOf("a", "b", "c"), rowIds(owned))
        val rolledBack = ThreadEventApply.applyEvent(owned, event("run.updated", """{"id":"r2","status":"rolled_back"}"""))!!
        assertEquals(listOf("a", "b"), rowIds(rolledBack))
    }

    @Test fun aCleanupProviderThreadEventDoesNotMakeThatThreadActive() {
        fun update(id: String, extra: String = "") = obj(
            """{"type":"provider-thread.updated","threadId":"t","occurredAt":"2026-01-02T00:00:00Z"$extra,"payload":{"id":"$id","appThreadId":"t"}}""")
        val current = ThreadEventApply.applyEvent(projection(), update("new", ""","cleanup":false"""))!!
        assertEquals("new", current.obj("thread").string("activeProviderThreadId"))
        val cleaned = ThreadEventApply.applyEvent(current, update("old", ""","cleanup":true"""))!!
        assertEquals("new", cleaned.obj("thread").string("activeProviderThreadId"))
        assertEquals(listOf("new", "old"), cleaned.objects("providerThreads").map { it.string("id") })
    }

    @Test fun recordEventsUpsertAndThreadEventsReplaceTheThread() {
        val p = projection()
        val message = ThreadEventApply.applyEvent(p, event("message.updated", """{"id":"m-new","role":"user","text":"Hi"}"""))!!
        assertEquals(listOf("m-b", "m-new"), message.objects("messages").map { it.string("id") })
        val renamed = ThreadEventApply.applyEvent(p, event("thread.metadata-updated", """{"id":"t","title":"Renamed"}"""))!!
        assertEquals("Renamed", renamed.obj("thread").string("title"))
        assertEquals("2026-01-02T00:00:00Z", renamed.string("updatedAt"))
        val visited = ThreadEventApply.applyEvent(p, event("thread.visited", """{"id":"t","title":"T","lastVisitedAt":"x"}"""))!!
        assertEquals("2026-01-01T00:00:00Z", visited.string("updatedAt"))
        val detached = ThreadEventApply.applyEvent(
            ThreadEventApply.applyEvent(p, event("provider-session.attached", """{"id":"s1"}"""))!!,
            event("provider-session.detached", """{"providerSessionId":"s1"}"""),
        )!!
        assertTrue(detached.objects("providerSessions").isEmpty())
    }

    @Test fun dedupedTurnItemBodiesComeBackFromTheirRecords() {
        val p = projection()
        // The server blanked the text the client already holds in message m-b (`acceptDedupedBodies`).
        val deduped = item("b", 2, "", streaming = true, status = "running", extra = ""","textOmitted":true""")
        val next = ThreadEventApply.applyEvent(p, event("turn-item.updated", deduped))!!
        assertEquals("Hel", itemText(next, "b"))
        assertFalse(next.objects("turnItems").single { it.string("id") == "b" }.containsKey("textOmitted"))
        // No record to restore from (pruned or never sent): refetch rather than show a blank reply.
        val orphan = item("c", 3, "", extra = ""","textOmitted":true""")
        assertNull(ThreadEventApply.applyEvent(p, event("turn-item.updated", orphan)))
    }

    @Test fun dedupedSubagentBodiesComeBackFromTheKnownRecord() {
        val p = ThreadEventApply.applyEvent(projection(), event("subagent.updated", """{"id":"s1","prompt":"Task","result":null,"status":"running"}"""))!!
        val next = ThreadEventApply.applyEvent(p, event("subagent.updated", """{"id":"s1","prompt":"","promptOmitted":true,"result":"Done","status":"completed"}"""))!!
        val record = next.objects("subagents").single()
        assertEquals("Task", record.string("prompt"))
        assertEquals("Done", record.string("result"))
        assertFalse(record.containsKey("promptOmitted"))
        assertNull(ThreadEventApply.applyEvent(projection(), event("subagent.updated", """{"id":"s2","prompt":"","promptOmitted":true,"result":null}""")))
    }

    @Test fun eventsItCannotApplyFallBack() {
        val p = projection()
        assertNull(ThreadEventApply.applyEvent(p, event("thread.deleted", """{"id":"t"}""")))
        assertNull(ThreadEventApply.applyEvent(p, event("future.event", """{"id":"t"}""")))
        assertNull(ThreadEventApply.applyEvent(p, event("thread.visit-recorded", """{"id":"t"}""")))
        assertNull(ThreadEventApply.applyEvent(p, obj("""{"type":"message.updated","threadId":"t","occurredAt":"x"}""")))
        assertSame(p, ThreadEventApply.applyEvent(p, event("message.updated", """{"id":"m"}""", threadId = "other")))
    }

    // --- sequencing -------------------------------------------------------------------------------------------------

    private fun delta(sequence: Int, offset: Int, chunk: String) =
        obj("""{"kind":"text-delta","sequence":$sequence,"target":"turn-item","id":"b","offset":$offset,"chunk":"$chunk","occurredAt":"2026-01-02T00:00:00Z"}""")
    private fun live(sequence: Int = 10) = ThreadLiveApply().apply { snapshot(obj("""{"kind":"snapshot","snapshotSequence":$sequence}""")) }

    @Test fun appliesInOrderAndSkipsWhatTheProjectionAlreadyHolds() {
        val live = live()
        val applied = live.receive(delta(11, 3, "lo"), projection(), null, false) as ThreadLiveApply.Outcome.Applied
        assertEquals("Hello", itemText(applied.projection, "b"))
        assertEquals(11L, live.sequence)
        assertEquals(ThreadLiveApply.Outcome.Skip, live.receive(delta(11, 3, "lo"), applied.projection, null, false))
        assertEquals(ThreadLiveApply.Outcome.Skip, live.receive(delta(9, 0, "x"), applied.projection, null, false))
    }

    @Test fun aSnapshotWithoutASequenceKeepsTheRefetchPath() {
        val live = ThreadLiveApply().apply { snapshot(obj("""{"kind":"snapshot"}""")) }
        assertEquals(ThreadLiveApply.Outcome.Refetch, live.receive(delta(11, 3, "lo"), projection(), null, false))
        val window = live.window(projection(), null, null, false)
        assertEquals(ThreadLiveApply.WindowState.Untracked, window.state)
        assertEquals(ThreadLiveApply.Outcome.Refetch, live.receive(delta(12, 3, "lo"), projection(), null, false))
    }

    @Test fun aFailedApplyStaysStaleUntilARefetchedWindowReplaysWhatFollowedIt() {
        val live = live()
        assertEquals(ThreadLiveApply.Outcome.Refetch, live.receive(delta(11, 7, "?"), projection(), null, false))
        // Stale: even a matching delta waits for the window.
        assertEquals(ThreadLiveApply.Outcome.Refetch, live.receive(delta(12, 3, "lo"), projection(), null, false))
        live.beginFetch()
        live.receive(delta(13, 3, "lo"), projection(), null, false)
        live.receive(delta(14, 5, "!"), projection(), null, false)
        // The window read at 13 already holds "Hello"; only 14 replays onto it.
        val windowAt13 = ThreadEventApply.applyTextDelta(projection(), delta(13, 3, "lo"))!!
        val result = live.window(windowAt13, 13, null, false)
        assertEquals(ThreadLiveApply.WindowState.Current, result.state)
        assertEquals("Hello!", itemText(result.projection, "b"))
        assertEquals(14L, live.sequence)
        assertFalse(live.stale)
    }

    @Test fun aReplayThatDoesNotFitDiverges() {
        val live = live()
        live.beginFetch()
        live.receive(delta(11, 9, "x"), projection(), null, false)
        assertEquals(ThreadLiveApply.WindowState.Diverged, live.window(projection(), 10, null, false).state)
        assertTrue(live.stale)
    }

    @Test fun anItemThatFitsTheProjectionButNotTheHeldWindowFallsBack() {
        val live = live()
        val window = obj("""{"thread":{"id":"t"},"turnItems":[],"visibleTurnItems":[]}""")
        assertEquals(ThreadLiveApply.Outcome.Refetch, live.receive(delta(11, 3, "lo"), projection(), window, true))
        val fresh = live()
        val applied = fresh.receive(obj("""{"kind":"event","sequence":11,"event":${event("message.updated", """{"id":"m2"}""")}}"""), projection(), window, true)
        assertTrue(applied is ThreadLiveApply.Outcome.Applied)
        assertEquals(listOf("m2"), (applied as ThreadLiveApply.Outcome.Applied).window!!.objects("messages").map { it.string("id") })
    }

    @Test fun partialTimelineRaisesItsWatermarkAsTurnItemsArrive() {
        val live = ThreadLiveApply().apply { snapshot(obj("""{"kind":"snapshot","snapshotSequence":10,"latestLocalTurnOrdinal":2}""")) }
        live.receive(obj("""{"kind":"event","sequence":11,"event":${event("turn-item.updated", item("n", 7, "x"))}}"""), projection(), null, true)
        assertEquals(7L, live.latestLocalTurnOrdinal)
    }
}
