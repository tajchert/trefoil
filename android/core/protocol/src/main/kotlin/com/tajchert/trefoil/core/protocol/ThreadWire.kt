/* Thread payload wire decoding adapted from T3 Code's packages/contracts/src/orchestrationV2IdTable.ts,
 * packages/shared/src/orchestrationV2DedupedBodies.ts and packages/shared/src/orchestrationV2BoundedSnapshot.ts
 * @ 53262fd9d93 (MIT). Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.core.protocol

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Undoes the thread payload compactions Trefoil opts into (`compactIds`, `compactTurnItems`, `dedupeBodies`; WS
 * `acceptCompactIds`, `acceptCompactTurnItems`, `acceptDedupedBodies`) so the rest of the client sees the full
 * `OrchestrationV2ThreadProjection` / history page shapes. Each step keys off a marker the payload carries (`ids`,
 * `turnItemsOmitLocalVisible`, `*Omitted`), so payloads from older servers, which never carry them, pass through
 * unchanged. See protocol/THREAD_PAYLOAD.md.
 *
 * Malformed tables (an index outside `ids`, a fractional index) throw [IllegalArgumentException]; callers treat that
 * like any undecodable response.
 */
object ThreadWire {
    /** Bodies a deduped turn item can be restored from (T3 `DedupedBodySource`). */
    interface BodySource {
        fun messageText(id: String): String?
        fun checkpointFiles(id: String): JsonArray?
        fun subagent(id: String): JsonObject?
    }

    /**
     * T3 `boundedSnapshotProjection` plus the `withRecordIdTable(…, "projection")` decode: for a `/bounded` response or a
     * `snapshot` stream item. Consumes `ids` and `turnItemsOmitLocalVisible` and returns the body with a full
     * `projection`. The same instance comes back when the body carries no marker.
     */
    fun decodeSnapshot(body: JsonObject): JsonObject {
        val ids = body["ids"] as? JsonArray
        val omitLocalVisible = (body["turnItemsOmitLocalVisible"] as? JsonPrimitive)?.booleanOrNull == true
        val raw = body["projection"] as? JsonObject
        if (raw == null) {
            return if (ids == null && !body.containsKey("turnItemsOmitLocalVisible")) body else body.without("ids", "turnItemsOmitLocalVisible")
        }
        var projection = if (ids != null) expandRecordIds(raw, ids) else raw
        if (omitLocalVisible) projection = restoreLocalVisibleTurnItems(projection)
        projection = restoreSnapshotBodies(projection)
        if (projection === raw && ids == null && !body.containsKey("turnItemsOmitLocalVisible")) return body
        val out = LinkedHashMap(body)
        out.remove("ids")
        out.remove("turnItemsOmitLocalVisible")
        out["projection"] = projection
        return JsonObject(out)
    }

    /**
     * For a `/history` page: the `ids` table indexes records at the page's top level (container `null`), then deduped
     * bodies come back from the page's own `messages` and `subagents` (T3 `restoreHistoryPageBodies`).
     */
    fun decodeHistoryPage(body: JsonObject): JsonObject {
        val ids = body["ids"] as? JsonArray
        val page = if (ids != null) expandRecordIds(body.without("ids"), ids) else body
        val messages = page.objects("messages")
        val subagents = page.objects("subagents")
        if (messages.isEmpty() && subagents.isEmpty()) return page
        val source = recordSource(messages, emptyList(), subagents)
        var changed = false
        val items = page.objects("items").map { row ->
            val item = row["item"] as? JsonObject ?: return@map row
            val next = restoreTurnItemBodies(item, source)
            if (next === item) row else {
                changed = true
                row.with("item", next)
            }
        }
        return if (changed) page.with("items", JsonArray(items)) else page
    }

    /**
     * T3 `expandRecordIds`: on each record of [container] (array elements, object values, and each record's `item`),
     * numbers under `id`/`*Id` and the numeric entries of `*Ids` arrays index [ids].
     */
    fun expandRecordIds(container: JsonObject, ids: JsonArray): JsonObject = mapValues(container) { _, value ->
        when (value) {
            is JsonArray -> mapArray(value) { if (it is JsonObject) expandRecord(it, ids) else it }
            is JsonObject -> expandRecord(value, ids)
            else -> value
        }
    }

    /** T3 `restoreLocalVisibleTurnItems`: `turnItems` omitted the items of local visible rows, which lead it. */
    fun restoreLocalVisibleTurnItems(projection: JsonObject): JsonObject {
        val threadId = projection.obj("thread").string("id")
        val local = projection.objects("visibleTurnItems")
            .filter { isLocalRow(it, threadId) }
            .mapNotNull { it["item"] as? JsonObject }
        if (local.isEmpty()) return projection
        val rest = projection["turnItems"] as? JsonArray ?: JsonArray(emptyList())
        return projection.with("turnItems", JsonArray(local + rest))
    }

    /** T3 `restoreSnapshotBodies`: restores local turn items from the projection's own records. */
    fun restoreSnapshotBodies(projection: JsonObject): JsonObject {
        val turnItems = projection.objects("turnItems")
        val rows = projection.objects("visibleTurnItems")
        if (turnItems.none(::hasBodyMarker) && rows.none { (it["item"] as? JsonObject)?.let(::hasBodyMarker) == true }) return projection
        val source = projectionSource(projection)
        val threadId = projection.obj("thread").string("id")
        val nextRows = rows.map { row ->
            val item = row["item"] as? JsonObject
            if (item == null || !isLocalRow(row, threadId)) row else {
                val next = restoreTurnItemBodies(item, source)
                if (next === item) row else row.with("item", next)
            }
        }
        val nextItems = turnItems.map { restoreTurnItemBodies(it, source) }
        return projection.with("visibleTurnItems", JsonArray(nextRows)).with("turnItems", JsonArray(nextItems))
    }

    /**
     * Records of [projection], latest wins (T3 `latestBodies`), for live `turn-item.updated` payloads; the snapshot
     * restore uses the same lookup.
     */
    fun projectionSource(projection: JsonObject): BodySource =
        recordSource(projection.objects("messages"), projection.objects("checkpoints"), projection.objects("subagents"))

    /** T3 `restoreTurnItemBodies`. Returns [item] itself when nothing is marked or no record matches. */
    fun restoreTurnItemBodies(item: JsonObject, source: BodySource): JsonObject = when (item.string("type")) {
        "user_message", "assistant_message" -> {
            val text = if (item.flag("textOmitted")) source.messageText(item.string("messageId")) else null
            if (text == null) item else item.without("textOmitted").with("text", JsonPrimitive(text))
        }
        "checkpoint" -> {
            val files = if (item.flag("filesOmitted")) source.checkpointFiles(item.string("checkpointId")) else null
            val total = (item["filesTotal"] as? JsonObject)?.let { (it["count"] as? JsonPrimitive)?.longOrNull }
            when {
                files == null -> item
                files.isEmpty() && (total ?: 0L) > 0L -> item
                item["filesTotal"] is JsonObject && total != null && files.size < total -> item.with("files", files)
                else -> item.without("filesOmitted", "filesTotal").with("files", files)
            }
        }
        "subagent" -> if (item.flag("promptOmitted") || item.flag("resultOmitted")) {
            restoreSubagentBodies(item, source.subagent(item.string("subagentId")))
        } else item
        else -> item
    }

    /** T3 `restoreSubagentBodies`, for subagent items and `subagent.updated` payloads. */
    fun restoreSubagentBodies(value: JsonObject, previous: JsonObject?): JsonObject {
        if (previous == null) return value
        val previousResult = previous["result"]
        val restorePrompt = value.flag("promptOmitted") && value.string("prompt").isEmpty() && previous.string("prompt").isNotEmpty()
        val restoreResult = value.flag("resultOmitted") && isNull(value["result"]) && !isNull(previousResult)
        if (!restorePrompt && !restoreResult) return value
        val keepPromptOmitted = if (restorePrompt) previous.flag("promptOmitted") else value.flag("promptOmitted")
        val keepResultOmitted = if (restoreResult) previous.flag("resultOmitted") else value.flag("resultOmitted")
        val out = LinkedHashMap(value)
        out.remove("promptOmitted")
        out.remove("resultOmitted")
        if (restorePrompt) out["prompt"] = previous.getValue("prompt")
        if (keepPromptOmitted) out["promptOmitted"] = JsonPrimitive(true)
        if (restoreResult) out["result"] = previousResult!!
        if (keepResultOmitted) out["resultOmitted"] = JsonPrimitive(true)
        return JsonObject(out)
    }

    /**
     * True when a deduped body is still blank: a message item's `textOmitted`, a checkpoint item's `filesOmitted` with no
     * files, or a subagent's blank `promptOmitted`/`resultOmitted`. Without `compactItemBodies` (which Trefoil does not
     * request) the server only blanks bodies the client already holds, so this means a record went missing.
     */
    fun hasUnrestoredBody(value: JsonObject): Boolean = when (value.string("type")) {
        "user_message", "assistant_message" -> value.flag("textOmitted")
        "checkpoint" -> value.flag("filesOmitted") && (value["files"] as? JsonArray).isNullOrEmpty()
        else -> (value.flag("promptOmitted") && value.string("prompt").isEmpty()) ||
            (value.flag("resultOmitted") && isNull(value["result"]))
    }

    /**
     * True when a decoded projection or history page still holds a message or checkpoint turn item whose deduped body
     * came back blank (its record was missing from the payload): `turnItems`, `visibleTurnItems[].item` and
     * `items[].item`. Subagent bodies are left out, since a record can carry its own omitted prompt or result. The client
     * reads such a payload again without `dedupeBodies`.
     */
    fun hasUnrestoredItems(value: JsonObject): Boolean {
        fun blank(item: JsonObject?) = item != null && item.string("type") in BODY_ITEM_TYPES && hasUnrestoredBody(item)
        return value.objects("turnItems").any(::blank) ||
            value.objects("visibleTurnItems").any { blank(it["item"] as? JsonObject) } ||
            value.objects("items").any { blank(it["item"] as? JsonObject) }
    }

    private val BODY_ITEM_TYPES = setOf("user_message", "assistant_message", "checkpoint")

    private fun hasBodyMarker(item: JsonObject): Boolean =
        item.flag("textOmitted") || item.flag("filesOmitted") || item.flag("promptOmitted") || item.flag("resultOmitted")

    private fun recordSource(messages: List<JsonObject>, checkpoints: List<JsonObject>, subagents: List<JsonObject>): BodySource =
        object : BodySource {
            private val messageText by lazy { messages.associate { it.string("id") to it["text"] } }
            private val checkpointFiles by lazy { checkpoints.associate { it.string("id") to it["files"] } }
            private val subagentRecords by lazy { subagents.associateBy { it.string("id") } }
            override fun messageText(id: String): String? = (messageText[id] as? JsonPrimitive)?.takeIf { it.isString }?.content
            override fun checkpointFiles(id: String): JsonArray? = checkpointFiles[id] as? JsonArray
            override fun subagent(id: String): JsonObject? = subagentRecords[id]
        }

    private fun isLocalRow(row: JsonObject, threadId: String): Boolean =
        row.string("visibility") == "local" || row.string("sourceThreadId") == threadId

    private fun expandRecord(record: JsonObject, ids: JsonArray): JsonObject = mapValues(record) { key, value ->
        when {
            value is JsonPrimitive && !value.isString && value !is JsonNull && isIdKey(key) -> lookup(value, ids)
            value is JsonArray && key.endsWith("Ids") ->
                mapArray(value) { if (it is JsonPrimitive && !it.isString && it !is JsonNull) lookup(it, ids) else it }
            key == "item" && value is JsonObject -> expandRecord(value, ids)
            else -> value
        }
    }

    private fun lookup(value: JsonPrimitive, ids: JsonArray): JsonElement {
        if (value.booleanOrNull != null) return value
        val index = value.longOrNull
        require(index != null || value.doubleOrNull == null) { "Thread payload id index is not an integer" }
        if (index == null) return value
        require(index in ids.indices.first.toLong()..ids.indices.last.toLong()) { "Thread payload id index is out of range" }
        return ids[index.toInt()]
    }

    private fun isIdKey(key: String) = key == "id" || key.endsWith("Id")

    private fun isNull(value: JsonElement?) = value == null || value is JsonNull

    private fun JsonObject.flag(key: String) = (get(key) as? JsonPrimitive)?.booleanOrNull == true

    private fun JsonObject.with(key: String, value: JsonElement) = JsonObject(LinkedHashMap(this).also { it[key] = value })

    private fun JsonObject.without(vararg keys: String): JsonObject =
        if (keys.none(::containsKey)) this else JsonObject(LinkedHashMap(this).also { map -> keys.forEach(map::remove) })

    /** Maps each value; returns the same instance when no value changed. */
    private inline fun mapValues(source: JsonObject, transform: (String, JsonElement) -> JsonElement): JsonObject {
        var out: LinkedHashMap<String, JsonElement>? = null
        for ((key, value) in source) {
            val next = transform(key, value)
            if (next !== value) {
                if (out == null) out = LinkedHashMap(source)
                out[key] = next
            }
        }
        return out?.let(::JsonObject) ?: source
    }

    private inline fun mapArray(source: JsonArray, transform: (JsonElement) -> JsonElement): JsonArray {
        var out: ArrayList<JsonElement>? = null
        source.forEachIndexed { index, value ->
            val next = transform(value)
            if (next !== value) {
                if (out == null) out = ArrayList(source)
                out!![index] = next
            }
        }
        return out?.let(::JsonArray) ?: source
    }
}
