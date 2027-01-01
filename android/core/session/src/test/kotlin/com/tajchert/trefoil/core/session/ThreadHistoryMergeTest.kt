// Cases ported from T3 Code (MIT), packages/client-runtime/src/state/threadHistoryMerge.test.ts @ 2b7b085254
package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.protocol.obj
import com.tajchert.trefoil.core.protocol.objects
import com.tajchert.trefoil.core.protocol.string
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ThreadHistoryMergeTest {
    private val threadId = "thread-1"

    private fun item(id: String, type: String = "command_execution", runId: String? = null, nodeId: String? = null, extra: Map<String, String> = emptyMap()) =
        buildJsonObject {
            put("id", id); put("type", type); put("threadId", threadId); put("runId", runId); put("nodeId", nodeId); put("status", "completed")
            extra.forEach { (key, value) -> put(key, value) }
        }

    private fun row(index: Int, source: String = threadId, visibility: String = "local") =
        row(item("item-$index"), index, source, visibility)

    private fun row(item: JsonObject, position: Int, source: String = threadId, visibility: String = "local") = buildJsonObject {
        put("position", position); put("visibility", visibility); put("sourceThreadId", source); put("sourceItemId", item.string("id")); put("item", item)
    }

    private fun projection(visible: List<JsonObject>, turnItems: List<JsonObject> = visible.map { it.obj("item") }, runs: List<JsonObject> = emptyList(),
                           attempts: List<JsonObject> = emptyList(), subagents: List<JsonObject> = emptyList()) = buildJsonObject {
        put("thread", buildJsonObject { put("id", threadId) })
        put("runs", JsonArray(runs)); put("attempts", JsonArray(attempts)); put("subagents", JsonArray(subagents))
        put("turnItems", JsonArray(turnItems))
        put("visibleTurnItems", JsonArray(visible.mapIndexed { position, entry -> JsonObject(entry + ("position" to JsonPrimitive(position))) }))
    }

    private fun page(items: List<JsonObject>, subagents: List<JsonObject> = emptyList()) = HistoryPage(items, "c-next", true, subagents, 1)
    private fun ids(projection: JsonObject) = ThreadHistoryMerge.visibleRows(projection).map { it.string("sourceItemId") }
    private fun positions(projection: JsonObject) = projection.objects("visibleTurnItems").map { it["position"]!!.jsonPrimitive.int }

    @Test fun prependsOlderRowsAndDedupesBySourceIdentity() {
        val merged = ThreadHistoryMerge.mergeOlderPage(projection(listOf(row(2), row(3))), page(listOf(row(0), row(1), row(2))))
        assertEquals(listOf("item-0", "item-1", "item-2", "item-3"), ids(merged))
        assertEquals(listOf(0, 1, 2, 3), positions(merged))
        assertEquals(listOf("item-2", "item-3", "item-0", "item-1"), merged.objects("turnItems").map { it.string("id") })
    }

    private fun ordered(ordinal: Int, source: String = threadId, visibility: String = "local") = row(
        JsonObject(item("item-$ordinal") + ("ordinal" to JsonPrimitive(ordinal))), ordinal, source, visibility)

    @Test fun ordersACrossingPageWithoutASharedRowByOrdinal() {
        val merged = ThreadHistoryMerge.mergeOlderPage(projection(listOf(ordered(2), ordered(5))), page(listOf(ordered(1), ordered(3), ordered(6))))
        assertEquals(listOf("item-1", "item-2", "item-3", "item-5", "item-6"), ids(merged))
        assertEquals(listOf(0, 1, 2, 3, 4), positions(merged))
    }

    @Test fun ordersACrossingPageThatSharesRowsWithoutRepeatingThem() {
        val current = projection(listOf(ordered(2), ordered(4), ordered(5)))
        val merged = ThreadHistoryMerge.mergeOlderPage(current, page(listOf(ordered(1), ordered(2), ordered(3), ordered(5), ordered(6))))
        assertEquals(listOf("item-1", "item-2", "item-3", "item-4", "item-5", "item-6"), ids(merged))
        assertEquals(listOf(0, 1, 2, 3, 4, 5), positions(merged))
    }

    @Test fun keepsThePageFirstWhenOrdinalsDoNotCrossOrRowsAreInherited() {
        val inOrder = ThreadHistoryMerge.mergeOlderPage(projection(listOf(ordered(4), ordered(5))), page(listOf(ordered(1), ordered(2))))
        assertEquals(listOf("item-1", "item-2", "item-4", "item-5"), ids(inOrder))
        val inherited = ThreadHistoryMerge.mergeOlderPage(projection(listOf(ordered(2))),
            page(listOf(ordered(1, source = "parent", visibility = "inherited"), ordered(3, source = "parent", visibility = "inherited"))))
        assertEquals(listOf("item-1", "item-3", "item-2"), ids(inherited))
    }

    @Test fun retainsLiveRowsThatArrivedAfterThePageWasFetched() {
        val merged = ThreadHistoryMerge.mergeOlderPage(projection(listOf(row(5), row(6))), page(listOf(row(3), row(4))))
        assertEquals(listOf("item-3", "item-4", "item-5", "item-6"), ids(merged))
    }

    @Test fun doesNotResurrectALocalItemHiddenWhileThePageWasInFlight() {
        val current = item("item-1", extra = mapOf("output" to "newer live output"))
        val base = projection(emptyList(), turnItems = listOf(current))
        val merged = ThreadHistoryMerge.mergeOlderPage(base, page(listOf(row(1))))
        assertSame(base, merged)
    }

    @Test fun keepsMergedRowsWhenALiveWindowArrives() {
        // Kotlin has no local event reducer: a live update is a fresh bounded window, fitted around held rows.
        val merged = ThreadHistoryMerge.mergeOlderPage(projection(listOf(row(2), row(3))), page(listOf(row(0), row(1))))
        val held = HeldHistory(ThreadHistoryMerge.visibleRows(merged), "c-top", true)
        val streamed = row(item("item-3", extra = mapOf("output" to "streamed")), 1)
        val (value, next) = ThreadHistoryMerge.reconcileWindow(projection(listOf(row(2), streamed)), held, "c-window", true)
        assertEquals(listOf("item-0", "item-1", "item-2", "item-3"), ids(value))
        assertEquals("streamed", ThreadHistoryMerge.visibleRows(value)[3].obj("item").string("output"))
        assertEquals("c-top", next.cursor)
    }

    @Test fun addsOlderSubagentRecordsAndKeepsTheNewerHeldRecord() {
        fun agent(id: String, model: String) = buildJsonObject { put("id", id); put("model", model); put("status", "completed") }
        val base = projection(listOf(row(1)), subagents = listOf(agent("agent-live", "live")))
        val merged = ThreadHistoryMerge.mergeOlderPage(base, page(emptyList(), listOf(agent("agent-old", "old"), agent("agent-live", "stale"))))
        assertEquals(listOf("agent-old" to "old", "agent-live" to "live"), merged.objects("subagents").map { it.string("id") to it.string("model") })
        assertSame(base, ThreadHistoryMerge.mergeOlderPage(base, page(emptyList())))
    }

    @Test fun doesNotConfuseIdenticalItemIdsFromDifferentSourceThreads() {
        val preview = row(item("item-1", extra = mapOf("title" to "newer inherited title")), 0, "fork-source", "inherited")
        val local = row(1)
        val base = projection(listOf(preview, local), turnItems = listOf(local.obj("item")))
        val older = listOf(row(0, "fork-source", "inherited"), row(1, "fork-source", "inherited"))
        val merged = ThreadHistoryMerge.mergeOlderPage(base, page(older))
        assertEquals(listOf("fork-source:item-0", "fork-source:item-1", "$threadId:item-1"), ThreadHistoryMerge.visibleRows(merged).map(ThreadHistoryMerge::rowKey))
        assertEquals("newer inherited title", ThreadHistoryMerge.visibleRows(merged)[1].obj("item").string("title"))
        assertEquals(listOf(local.obj("item")), merged.objects("turnItems"))
        assertSame(merged, ThreadHistoryMerge.mergeOlderPage(merged, page(older)))
    }

    @Test fun keepsAHistoryInterruptResultVisibleWhenItsRequestWasRetained() {
        val runId = "run-interrupt"; val nodeId = "node-interrupt"
        val request = item("item-interrupt-request", "run_interrupt_request", runId, nodeId)
        val result = item("item-interrupt-result", "run_interrupt_result", runId, nodeId)
        val recent = row(5)
        fun run(status: String) = buildJsonObject { put("id", runId); put("status", status); put("rootNodeId", nodeId); put("startedAt", "2026-06-20T00:00:00Z") }
        val attempt = buildJsonObject { put("id", "attempt-1"); put("runId", runId); put("rootNodeId", nodeId); put("status", "running") }
        val coldOpen = projection(listOf(recent), turnItems = listOf(request, recent.obj("item")), runs = listOf(run("running")), attempts = listOf(attempt))

        assertEquals(listOf("item-interrupt-request", "item-5"), ids(ThreadHistoryMerge.mergeOlderPage(coldOpen, page(listOf(row(request, 0))))))
        val rolledBack = JsonObject(coldOpen + ("runs" to JsonArray(listOf(run("rolled_back")))))
        assertEquals(listOf("item-5"), ids(ThreadHistoryMerge.mergeOlderPage(rolledBack, page(listOf(row(request, 0))))))

        val merged = ThreadHistoryMerge.mergeOlderPage(coldOpen, page(listOf(row(result, 0))))
        assertEquals(listOf("item-interrupt-result", "item-5"), ids(merged))
        assertTrue(merged.objects("turnItems").any { it.string("type") == "run_interrupt_request" })
        assertTrue(merged.objects("turnItems").any { it.string("type") == "run_interrupt_result" })
    }

    @Test fun startsTurnSkipsSteers() {
        fun message(intent: String?) = row(buildJsonObject { put("id", "m"); put("type", "user_message"); put("inputIntent", intent) }, 0)
        assertFalse(ThreadHistoryMerge.startsTurn(listOf(row(1), message("steer"), message("promoted_queued_to_steer"))))
        assertTrue(ThreadHistoryMerge.startsTurn(listOf(message(null))))
        assertTrue(ThreadHistoryMerge.startsTurn(listOf(row(item("n", "notification"), 0))))
    }

    @Test fun reconcileWindowKeepsHeldRowsAndCursorOnOverlap() {
        val held = HeldHistory((0..5).map { row(it) }, "c-top", true)
        // The window slid forward by two rows and gained two new ones.
        val (value, next) = ThreadHistoryMerge.reconcileWindow(projection((4..7).map { row(it) }), held, "c-window", true)
        assertEquals((0..7).map { "item-$it" }, ids(value))
        assertEquals((0..7).toList(), positions(value))
        assertEquals("c-top", next.cursor)
        assertTrue(next.hasMore)
        assertEquals(8, next.olderRows.size)
    }

    @Test fun reconcileWindowIgnoresALeadingStopRequestWhenFindingTheOverlap() {
        val held = HeldHistory((0..3).map { row(it) }, "c-top", false)
        val stop = row(item("stop", "run_interrupt_request"), 0)
        val (value, next) = ThreadHistoryMerge.reconcileWindow(projection(listOf(stop) + (2..4).map { row(it) }), held, "c-window", true)
        assertEquals("c-top", next.cursor)
        assertEquals(listOf("item-0", "item-1", "stop", "item-2", "item-3", "item-4"), ids(value))
        assertEquals((0..5).toList(), positions(value))
    }

    @Test fun reconcileWindowResetsWithoutOverlap() {
        val held = HeldHistory((0..3).map { row(it) }, "c-top", true)
        val window = projection((10..12).map { row(it) })
        val (value, next) = ThreadHistoryMerge.reconcileWindow(window, held, "c-window", false)
        assertSame(window, value)
        assertEquals(HeldHistory(emptyList(), "c-window", false), next)
        assertFalse(next.expanded)
    }

    @Test fun reconcileWindowWithNothingHeldTakesTheWindowCursor() {
        val window = projection((0..2).map { row(it) })
        val (value, next) = ThreadHistoryMerge.reconcileWindow(window, HeldHistory.EMPTY, "c-window", true)
        assertSame(window, value)
        assertEquals("c-window", next.cursor)
    }

    @Test fun neverPrintsTheCursor() {
        val secret = "cursor-secret-value"
        assertFalse(secret in HistoryPage(emptyList(), secret, true, emptyList(), 1).toString())
        assertFalse(secret in HeldHistory(listOf(row(1)), secret, true).toString())
    }

    @Test fun parsesAHistoryPageFixture() {
        val page = HistoryPage.parse(IssueWireTest.fixture("history-page.json"))
        assertEquals(3, page.items.size)
        assertTrue(page.hasMore)
        assertEquals(1, page.subagents.size)
        assertTrue(ThreadHistoryMerge.startsTurn(page.items))
    }
}
