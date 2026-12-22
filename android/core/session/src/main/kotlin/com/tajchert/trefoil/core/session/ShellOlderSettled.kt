package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.OlderSettledCursor
import com.tajchert.trefoil.core.model.OlderSettledPages
import com.tajchert.trefoil.core.model.OlderSettledStatus
import com.tajchert.trefoil.core.model.OlderSettledThreads
import com.tajchert.trefoil.core.model.ThreadSummary
import com.tajchert.trefoil.core.model.isOlderSettledThread
import com.tajchert.trefoil.core.model.olderSettledMillis
import com.tajchert.trefoil.core.protocol.ShellWire
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** T3 client-runtime `OLDER_SETTLED_PAGE_SIZE`: rows per "Load older threads" step. */
internal const val OLDER_SETTLED_PAGE_SIZE = 25

/** T3 client-runtime `COUNT_REREAD_DELAY`: a burst of removals costs one count read. */
internal const val OLDER_SETTLED_COUNT_REREAD_MS = 500L

/** How long after a failed family read of the open thread it is read once more. */
internal const val FAMILY_RETRY_MS = 2_000L

/**
 * Whether the shell subscription may be slim: T3 client-runtime `shellIdentity` (state/shell.ts) sends
 * `omitIdleSubagents` only to servers advertising `shellThreadFamilies` and `omitOlderSettled` only with it and
 * `shellOlderSettled`. Trefoil opts into both together, from the route's descriptor `capabilities` (known before the
 * socket opens); a descriptor naming neither (older servers) keeps the complete shell. Literal JSON `true` only.
 */
internal fun slimShellSupported(capabilities: JsonObject?): Boolean {
    fun flag(key: String) = (capabilities?.get(key) as? JsonPrimitive)?.let { !it.isString && it.content == "true" } == true
    return flag("shellThreadFamilies") && flag("shellOlderSettled")
}

/**
 * The `olderSettled` cut of an authoritative (already expanded) shell snapshot, or null when it has none or it is
 * malformed (the shell is then treated as complete). Counts of non-positive or unnamed projects are dropped.
 */
internal fun olderSettledCut(snapshot: JsonObject): OlderSettledThreads? {
    val older = snapshot["olderSettled"] as? JsonObject ?: return null
    val before = (older["before"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    val beforeMillis = olderSettledMillis(before) ?: return null
    return OlderSettledThreads(before, beforeMillis, olderSettledCounts(older["counts"]))
}

internal fun olderSettledCounts(value: Any?): Map<String, Int> = (value as? JsonArray).orEmpty().mapNotNull { entry ->
    val obj = entry as? JsonObject ?: return@mapNotNull null
    val projectId = (obj["projectId"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return@mapNotNull null
    val count = (obj["count"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it > 0 } ?: return@mapNotNull null
    projectId to count.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}.toMap()

/** `OrchestrationV2GetOlderSettledThreadsInput` for the page below [cursor] in [projectId]'s scope (null: every project). */
internal fun olderSettledPageInput(cursor: OlderSettledCursor, projectId: String?): JsonObject = buildJsonObject {
    put("before", buildJsonObject { put("settledAt", cursor.settledAt); cursor.threadId?.let { put("threadId", it) } })
    projectId?.let { put("projectIds", buildJsonArray { add(JsonPrimitive(it)) }) }
    put("limit", OLDER_SETTLED_PAGE_SIZE)
    put("compactShell", true); put("compactIds", true)
}

/** A `limit: 0` read: only the counts below the cut, as the snapshot's `olderSettled.counts` count them. */
internal fun olderSettledCountInput(before: String): JsonObject = buildJsonObject {
    put("before", buildJsonObject { put("settledAt", before) })
    put("limit", 0)
}

/** `OrchestrationV2GetThreadFamilyInput`. */
internal fun threadFamilyInput(threadId: String): JsonObject = buildJsonObject {
    put("threadId", threadId); put("compactShell", true); put("compactIds", true)
}

/**
 * Expands a compact shell reply (`OrchestrationV2ThreadFamily`, `OrchestrationV2OlderSettledThreadsPage`): the
 * container carries `compactShell` and `ids` itself, which [ShellWire] reads on a snapshot stream item.
 */
internal fun expandShellReply(reply: JsonObject): JsonObject {
    if ("compactShell" !in reply && "ids" !in reply) return reply
    val item = buildJsonObject {
        put("kind", "snapshot")
        reply["compactShell"]?.let { put("compactShell", it) }
        reply["ids"]?.let { put("ids", it) }
        put("snapshot", JsonObject(reply - "compactShell" - "ids"))
    }
    return ShellWire.expandStreamItem(item)["snapshot"] as? JsonObject ?: JsonObject(emptyMap())
}

internal fun JsonObject.replySequence(): Long =
    (this["snapshotSequence"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it >= 0 } ?: 0L

/**
 * [OlderSettledThreads] after a page of [rows] read below the scope's frontier: a short page (or a last row without a
 * settle time) loads the scope completely, otherwise its last row is the next cursor (T3 `pagesAtom`).
 */
internal fun OlderSettledThreads.withPage(projectId: String?, rows: List<ThreadSummary>): OlderSettledThreads {
    val last = rows.lastOrNull()
    val lastMillis = olderSettledMillis(last?.settledAt)
    val frontier = if (rows.size < OLDER_SETTLED_PAGE_SIZE || last == null || lastMillis == null) null
        else OlderSettledCursor(last.settledAt!!, lastMillis, last.id)
    val loaded = (pages[projectId]?.loaded ?: 0) + rows.size
    return copy(pages = pages + (projectId to OlderSettledPages(frontier, OlderSettledStatus.Ready, loaded)))
}

/**
 * [OlderSettledThreads] kept across a connection loss: the pages stay with the on-demand rows they read (a resume
 * without a snapshot keeps both; a snapshot replaces both), and a page in flight, whose reply the old connection
 * drops, is ready to ask again.
 */
internal fun OlderSettledThreads.idle(): OlderSettledThreads =
    if (pages.values.none { it.status == OlderSettledStatus.Loading }) this
    else copy(pages = pages.mapValues { (_, page) -> if (page.status == OlderSettledStatus.Loading) page.copy(status = OlderSettledStatus.Ready) else page })

/**
 * T3 `olderSettledCountKey`: what in the held rows can move the older counts (each listed row settled or created before
 * the cut, with its project and whether it counts as older). A change re-reads the counts.
 */
internal fun olderSettledCountKey(threads: List<ThreadSummary>, beforeMillis: Long): Set<Triple<String, String, Boolean>> =
    threads.mapNotNullTo(HashSet()) { olderSettledCountEntry(it, beforeMillis) }

/** One row's part of [olderSettledCountKey]: a changed row moves the counts exactly when its entry changes. */
internal fun olderSettledCountEntry(thread: ThreadSummary, beforeMillis: Long): Triple<String, String, Boolean>? {
    if (thread.relationshipToParent == "subagent" || thread.sideChat || thread.workflowStep) return null
    val older = isOlderSettledThread(thread, beforeMillis)
    val created = olderSettledMillis(thread.createdAt)
    return if (older || (created != null && created < beforeMillis)) Triple(thread.id, thread.projectId, older) else null
}

internal fun OlderSettledThreads.withStatus(projectId: String?, status: OlderSettledStatus): OlderSettledThreads {
    val current = pages[projectId] ?: OlderSettledPages(frontier(projectId))
    return copy(pages = pages + (projectId to current.copy(status = status)))
}

/**
 * Rows a slim shell left out and the client read on demand (older settled pages, thread families), memory only and
 * never persisted (T3 `createThreadFamilyAtoms`). They list behind shell rows, which always win: shell deltas carry
 * every change. A row read before the shell removed that thread is stale and dropped. Not thread-safe; the client
 * calls it under its lifecycle lock.
 */
internal class ShellExtraRows {
    private class Extra(val row: ThreadSummary, val readSequence: Long)
    private val rows = LinkedHashMap<String, Extra>()
    private val removedAt = HashMap<String, Long>()

    val isEmpty: Boolean get() = rows.isEmpty()

    /** Forgets every row: on an environment switch, and when a new authoritative snapshot lands (rows are read again for it). */
    fun clear() { rows.clear(); removedAt.clear() }

    /** A shell delta at [sequence] removed [threadId] (deleted, archived away, or moved out of the active list). */
    fun removed(threadId: String, sequence: Long?) {
        val at = sequence ?: Long.MAX_VALUE
        removedAt[threadId] = maxOf(at, removedAt[threadId] ?: -1)
        rows[threadId]?.let { if (it.readSequence < at) rows.remove(threadId) }
    }

    /** Adds rows read at [readSequence], except those a later shell delta removed. Returns whether any row changed. */
    fun add(read: List<ThreadSummary>, readSequence: Long): Boolean {
        var changed = false
        for (row in read) {
            if ((removedAt[row.id] ?: -1) > readSequence) continue
            val existing = rows[row.id]
            if (existing != null && existing.readSequence > readSequence) continue
            if (existing?.row != row) changed = true
            rows[row.id] = Extra(row, readSequence)
        }
        return changed
    }

    /** [shell] followed by the extra rows it does not hold. */
    fun merge(shell: List<ThreadSummary>): List<ThreadSummary> {
        if (rows.isEmpty()) return shell
        val present = shell.mapTo(HashSet(shell.size)) { it.id }
        val missing = rows.values.mapNotNull { extra -> extra.row.takeIf { it.id !in present } }
        return if (missing.isEmpty()) shell else shell + missing
    }
}
