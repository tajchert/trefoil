// Adapted from T3 Code (MIT), packages/client-runtime/src/state/threadHistoryMerge.ts,
// packages/client-runtime/src/state/threads.ts (startsTurn) and packages/shared/src/orchestrationV2Timeline.ts @ 2b7b085254
package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.protocol.obj
import com.tajchert.trefoil.core.protocol.objects
import com.tajchert.trefoil.core.protocol.string
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/**
 * One `GET /api/orchestration/threads/{id}/history` page (T3 `ThreadHistoryPage`): [items] are projected turn rows
 * (`{position, visibility, sourceThreadId, sourceItemId, item}`), oldest first, ending just before the request cursor.
 * [nextCursor] is opaque: never logged, parsed or built.
 */
internal data class HistoryPage(
    val items: List<JsonObject>, val nextCursor: String?, val hasMore: Boolean,
    val subagents: List<JsonObject>, val snapshotSequence: Long,
    /** The server saw a user prompt before this page (T3 `hasEarlierUserMessage`); false from older servers. */
    val hasEarlierUserMessage: Boolean = false,
    /** A page not attached to the held timeline (T3 `detached`, history-gap reads only). */
    val detached: Boolean = false,
) {
    /** Never prints the cursor. */
    override fun toString() = "HistoryPage(items=${items.size}, hasMore=$hasMore, subagents=${subagents.size})"

    companion object {
        fun parse(body: JsonObject) = HistoryPage(
            items = body.objects("items"),
            nextCursor = body.cursor("nextCursor"),
            hasMore = (body["hasMoreHistory"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true,
            subagents = body.objects("subagents"),
            snapshotSequence = (body["snapshotSequence"] as? JsonPrimitive)?.longOrNull ?: 0L,
            hasEarlierUserMessage = (body["hasEarlierUserMessage"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true,
            detached = (body["detached"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true,
        )
    }
}

/**
 * Older history the selected thread holds beyond its bounded window. [olderRows] are every visible row the timeline held
 * after the last merge, oldest first (the window's rows included), so a later window that slid forward still finds its
 * oldest row among them. [cursor] and [hasMore] describe the top of the loaded history. [subagents] are the records older
 * pages added. Empty [olderRows]: nothing beyond the window is held.
 */
internal data class HeldHistory(
    val olderRows: List<JsonObject>, val cursor: String?, val hasMore: Boolean,
    val subagents: List<JsonObject> = emptyList(),
) {
    val expanded: Boolean get() = olderRows.isNotEmpty()
    /** Never prints the cursor. */
    override fun toString() = "HeldHistory(rows=${olderRows.size}, hasMore=$hasMore, subagents=${subagents.size})"

    companion object { val EMPTY = HeldHistory(emptyList(), null, false) }
}

/** An opaque, non-blank cursor string, or null. */
internal fun JsonObject.cursor(key: String): String? =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotBlank() }

/** Only a JSON `true` (not the string "true") counts. */
internal fun JsonObject.flagTrue(key: String): Boolean =
    (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true

/** Pure merge rules for server-paged thread history; see T3 `threadHistoryMerge.ts`. */
internal object ThreadHistoryMerge {
    private val REQUEST_TYPES = setOf("run_interrupt_request", "approval_request", "user_input_request")

    /** Row identity: inherited rows of different source threads can share item ids. */
    fun rowKey(row: JsonObject): String = "${row.string("sourceThreadId")}:${row.string("sourceItemId")}"

    /**
     * Whether [rows] hold a turn start: a notification, or a user message that is not a steer (steers join a running turn;
     * every other user message opens one).
     */
    fun startsTurn(rows: List<JsonObject>): Boolean = rows.any { row ->
        val item = row.obj("item")
        when (item.string("type")) {
            "notification" -> true
            "user_message" -> item.string("inputIntent") !in setOf("steer", "promoted_queued_to_steer")
            else -> false
        }
    }

    /**
     * Prepends [page]'s rows the projection does not hold yet (T3 `mergeOlderHistoryIntoProjection` and
     * `mergeOlderSubagentsIntoProjection`). A row held on both sides keeps the current (live) row; a local row whose
     * live item is hidden stays hidden, except visible interrupt, approval and user-input requests; rows of rolled-back
     * runs are skipped. New local items join `turnItems`, and visible positions are renumbered 0..n-1. Returns
     * [projection] itself when nothing changed.
     */
    fun mergeOlderPage(projection: JsonObject, page: HistoryPage): JsonObject =
        mergeOlderSubagents(mergeOlderRows(projection, page.items), page.subagents)

    /**
     * Fits held older history around a fresh bounded [window] (a snapshot or refetch; see BRIEF D3). When the window's
     * oldest row is among [held]'s rows, the held rows older than it are kept (merged by [mergeOlderPage]'s rules, so
     * the window's live rows win) together with the held top cursor. Otherwise the window moved past everything held:
     * the held rows are dropped and the window's own [windowCursor] and [windowHasMore] apply.
     */
    fun reconcileWindow(window: JsonObject, held: HeldHistory, windowCursor: String?, windowHasMore: Boolean): Pair<JsonObject, HeldHistory> {
        val reset = window to HeldHistory(emptyList(), windowCursor, windowHasMore)
        if (!held.expanded) return reset
        val oldest = oldestRow(visibleRows(window)) ?: return reset
        val overlap = held.olderRows.indexOfFirst { rowKey(it) == rowKey(oldest) }
        if (overlap < 0) return reset
        val merged = mergeOlderPage(window, HistoryPage(held.olderRows.subList(0, overlap), held.cursor, held.hasMore, held.subagents, 0))
        return merged to HeldHistory(visibleRows(merged), held.cursor, held.hasMore, held.subagents)
    }

    /**
     * Identity of the history top of position-ordered [rows]: the key of the oldest row. A window can carry stop requests
     * from before its range; they say nothing about where it starts, so the oldest other row counts.
     */
    fun topKey(rows: List<JsonObject>): String? = oldestRow(rows)?.let(::rowKey)

    private fun oldestRow(rows: List<JsonObject>): JsonObject? =
        rows.firstOrNull { it.obj("item").string("type") != "run_interrupt_request" } ?: rows.firstOrNull()

    /** Visible rows in position order (the stable sort keeps wire order for rows without one). */
    fun visibleRows(projection: JsonObject): List<JsonObject> =
        projection.objects("visibleTurnItems").sortedBy { (it["position"] as? JsonPrimitive)?.intOrNull ?: Int.MAX_VALUE }

    private fun mergeOlderRows(projection: JsonObject, olderItems: List<JsonObject>): JsonObject {
        if (olderItems.isEmpty() || projection["visibleTurnItems"] !is JsonArray) return projection
        val current = visibleRows(projection)
        val threadId = projection.obj("thread").string("id")
        val currentByKey = current.associateBy(::rowKey)
        val runs = projection.objects("runs")
        val attempts = projection.objects("attempts")
        val turnItems = projection.objects("turnItems")
        val rolledBackRuns = runs.filter { it.string("status") == "rolled_back" }.map { it.string("id") }.toSet()
        val turnItemById = LinkedHashMap<String, JsonObject>().apply { turnItems.forEach { putIfAbsent(it.string("id"), it) } }
        var turnItemsChanged = false
        val pageKeys = mutableSetOf<String>()
        val page = mutableListOf<JsonObject>()
        for (pageRow in olderItems) {
            val key = rowKey(pageRow)
            if (key in pageKeys) continue
            var row = currentByKey[key] ?: pageRow
            val local = row.string("visibility") == "local" || row.string("sourceThreadId") == threadId
            if (key !in currentByKey && local) {
                val currentItem = turnItemById[row.string("sourceItemId")]
                // Hidden live items stay hidden. Snapshots also retain interrupt requests and pending request cards
                // outside the visible window; their history page shows them.
                if (currentItem != null) {
                    if (currentItem.string("type") !in REQUEST_TYPES || !isTurnItemVisible(currentItem, runs, attempts, turnItems)) continue
                    row = JsonObject(row + ("item" to currentItem))
                }
                // A rollback can arrive before a history page for rows outside the loaded window.
                val runId = row.obj("item").runId()
                if (runId != null && runId in rolledBackRuns) continue
            }
            pageKeys += key
            page += row
            val itemId = row.string("sourceItemId")
            if (local && itemId !in turnItemById) { turnItemById[itemId] = row.obj("item"); turnItemsChanged = true }
        }
        if (page.isEmpty()) return projection
        val visible = if (crosses(current, page, threadId)) placeByOrdinal(current, page) else interleavePage(current, page, pageKeys)
        if (!turnItemsChanged && visible.size == current.size && visible.indices.all { visible[it] === current[it] }) return projection
        return JsonObject(projection + mapOf(
            "turnItems" to JsonArray(turnItemById.values.toList()),
            "visibleTurnItems" to JsonArray(renumber(visible)),
        ))
    }

    /**
     * A live update can restore a row before the end of the page, so the two ranges cross (T3 `crossesCurrent`). Only this
     * thread's own rows have comparable ordinals.
     */
    private fun crosses(current: List<JsonObject>, page: List<JsonObject>, threadId: String): Boolean {
        val first = current.firstOrNull()?.ordinal() ?: return false
        val last = page.lastOrNull()?.ordinal() ?: return false
        return first < last && (current + page).all {
            it.string("visibility") == "local" && it.string("sourceThreadId") == threadId && it.ordinal() != null
        }
    }

    private fun placeByOrdinal(current: List<JsonObject>, page: List<JsonObject>): List<JsonObject> {
        val held = current.mapTo(HashSet(), ::rowKey)
        val fresh = page.filter { rowKey(it) !in held }
        val merged = ArrayList<JsonObject>(current.size + fresh.size)
        var next = 0
        for (row in current) {
            while (next < fresh.size && fresh[next].ordinal()!! < row.ordinal()!!) merged += fresh[next++]
            merged += row
        }
        merged += fresh.subList(next, fresh.size)
        return merged
    }

    private fun JsonObject.ordinal(): Long? = (obj("item")["ordinal"] as? JsonPrimitive)?.longOrNull

    /**
     * A page is a contiguous history range, so current rows before its first shared row are older than the page start,
     * and new page rows sit just before the next row both lists share.
     */
    private fun interleavePage(current: List<JsonObject>, page: List<JsonObject>, pageKeys: Set<String>): List<JsonObject> {
        val currentIndex = HashMap<String, Int>().apply { current.forEachIndexed { index, row -> putIfAbsent(rowKey(row), index) } }
        val merged = ArrayList<JsonObject>(current.size + page.size)
        var pending = mutableListOf<JsonObject>()
        var next = 0
        fun emitCurrentThrough(end: Int) {
            while (next < end) {
                val row = current[next++]
                if (rowKey(row) !in pageKeys) merged += row
            }
        }
        for (row in page) {
            val index = currentIndex[rowKey(row)]
            if (index == null) { pending += row; continue }
            emitCurrentThrough(index + 1)
            merged += pending; merged += row
            pending = mutableListOf()
        }
        merged += pending
        emitCurrentThrough(current.size)
        return merged
    }

    private fun renumber(rows: List<JsonObject>): List<JsonObject> = rows.mapIndexed { position, row ->
        if ((row["position"] as? JsonPrimitive)?.intOrNull == position) row else JsonObject(row + ("position" to JsonPrimitive(position)))
    }

    /** Adds the records of older subagents; a record already held is newer and stays. */
    private fun mergeOlderSubagents(projection: JsonObject, older: List<JsonObject>): JsonObject {
        if (older.isEmpty()) return projection
        val heldAgents = projection.objects("subagents")
        val held = heldAgents.map { it.string("id") }.toSet()
        val added = older.filter { it.string("id") !in held }.distinctBy { it.string("id") }
        if (added.isEmpty()) return projection
        return JsonObject(projection + ("subagents" to JsonArray(added + heldAgents)))
    }

    private fun JsonObject.runId(): String? = (get("runId") as? JsonPrimitive)?.takeUnless { it == JsonNull }?.contentOrNull

    /** T3 `isOrchestrationV2TurnItemVisible`. */
    private fun isTurnItemVisible(item: JsonObject, runs: List<JsonObject>, attempts: List<JsonObject>, items: List<JsonObject>): Boolean {
        val runId = item.runId()
        if (runId != null && runs.any { it.string("id") == runId && it.string("status") == "rolled_back" }) return false
        // A steer can return to the queue before delivery; its retained item stays out of history until its run starts.
        if (item.string("type") == "user_message" && item.string("inputIntent") == "queued_turn" && runId != null &&
            runs.any { run -> run.string("id") == runId && isHeldRun(run) }) return false
        return !isSupersededInterrupt(item, attempts, items)
    }

    private fun isHeldRun(run: JsonObject): Boolean =
        run.string("status") == "queued" || (run.string("status") == "cancelled" && (run["startedAt"] == null || run["startedAt"] == JsonNull))

    private fun isSupersededInterrupt(item: JsonObject, attempts: List<JsonObject>, items: List<JsonObject>): Boolean {
        val runId = item.runId()
        val nodeId = (item["nodeId"] as? JsonPrimitive)?.takeUnless { it == JsonNull }?.contentOrNull
        if (item.string("type") != "run_interrupt_result" || runId == null || nodeId == null) return false
        val superseded = attempts.any { it.string("runId") == runId && it.string("rootNodeId") == nodeId && it.string("status") == "superseded" }
        if (!superseded) return false
        // Show paired stop-then-steer results; hide legacy plain-steer results without matching requests.
        return items.none { it.string("type") == "run_interrupt_request" && it.string("status") != "cancelled" && it.runId() == runId }
    }
}
