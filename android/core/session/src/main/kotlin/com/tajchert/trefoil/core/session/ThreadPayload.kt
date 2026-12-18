// Load-earlier continuation budget adapted from T3 Code (MIT), packages/client-runtime/src/state/threadHistoryMerge.ts
// (nextEarlierHistoryContinuationBudget) @ 53262fd9d93. Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
package com.tajchert.trefoil.core.session

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/**
 * Thread payload opt-ins Trefoil sends (protocol/THREAD_PAYLOAD.md). Servers that predate a flag ignore it (Effect
 * Schema drops excess keys) and answer the full shape, which [com.tajchert.trefoil.core.protocol.ThreadWire] passes
 * through unchanged. `compactItemBodies`, `deferWork`/`deferTurns` and `historyGap` are deliberately not requested: they
 * need detail reads and timeline rows this client does not have yet.
 */
internal val THREAD_PAYLOAD_OPT_INS = listOf("acceptCompactIds", "acceptCompactTurnItems", "acceptDedupedBodies", "acceptPrunedOffWindowMessages")
internal val BOUNDED_PAYLOAD_QUERY = listOf("compactTurnItems", "dedupeBodies", "compactIds", "pruneOffWindowMessages")
internal val HISTORY_PAYLOAD_QUERY = listOf("dedupeBodies", "compactIds")

/**
 * The last `/bounded` windows per (environment id, thread id) with their `ETag`, so a refetch of an unchanged thread costs a
 * 304 instead of the whole window. In memory only (windows are conversation content) and thread-safe: reads run off the
 * lifecycle lock. Holds the selected thread and the one before it ([maxEntries]); the client drops an environment's
 * windows when it forgets the environment and all of them on a full reset.
 */
internal class BoundedEtagCache<T>(private val maxEntries: Int = 2) {
    class Entry<T>(val etag: String, val value: T)

    private val entries = LinkedHashMap<Pair<String, String>, Entry<T>>(maxEntries + 1, 0.75f, true)

    /** 304 answers so far; the perf and session tests read it. */
    @Volatile var notModifiedCount = 0; private set

    @Synchronized fun get(key: Pair<String, String>): Entry<T>? = entries[key]

    @Synchronized fun put(key: Pair<String, String>, etag: String, value: T) {
        entries[key] = Entry(etag, value)
        while (entries.size > maxEntries) entries.remove(entries.keys.first())
    }

    @Synchronized fun remove(key: Pair<String, String>) { entries.remove(key) }

    @Synchronized fun forgetEnvironment(environmentId: String?) { entries.keys.removeAll { it.first == environmentId } }

    @Synchronized fun clear() = entries.clear()

    val size: Int @Synchronized get() = entries.size

    @Synchronized fun notModified() { notModifiedCount++ }
}

/**
 * Whether a Load earlier keeps paging after [page] (T3 `nextEarlierHistoryContinuationBudget`): until a page shows an
 * earlier user prompt or a turn start, within [MAX_HISTORY_PAGES] pages, [MAX_HISTORY_ITEMS] rows and
 * [MAX_HISTORY_BYTES] of response. A server that sets `hasEarlierUserMessage` decides; older servers fall back to the
 * rows themselves.
 */
internal object HistoryContinuation {
    class Budget(val pages: Int = 0, val items: Int = 0, val bytes: Long = 0)

    /**
     * [responseBytes] is the page's response length when the server sent one (`Content-Length`); otherwise the rows are
     * serialised to estimate it, as T3 does.
     */
    fun next(page: HistoryPage, budget: Budget, responseBytes: Long? = null): Budget? {
        if (page.detached || !page.hasMore) return null
        val wantsMore = page.hasEarlierUserMessage || page.items.none(::startsTurnOrUserPrompt)
        if (!wantsMore) return null
        val pages = budget.pages + 1
        val items = budget.items + page.items.size
        if (pages >= MAX_HISTORY_PAGES || items >= MAX_HISTORY_ITEMS) return null
        val bytes = budget.bytes + (responseBytes?.takeIf { it >= 0 } ?: JsonArray(page.items).toString().length.toLong())
        return if (bytes >= MAX_HISTORY_BYTES) null else Budget(pages, items, bytes)
    }

    private fun startsTurnOrUserPrompt(row: JsonObject): Boolean {
        if (ThreadHistoryMerge.startsTurn(listOf(row))) return true
        val item = row["item"] as? JsonObject ?: return false
        return item.stringOrNull("type") == "user_message" && item.stringOrNull("createdBy") == "user"
    }

    private fun JsonObject.stringOrNull(key: String) = (get(key) as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content
}
