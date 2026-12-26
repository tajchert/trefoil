/* Shell wire compaction and string-table decoding adapted from T3 Code's
 * packages/contracts/src/orchestrationV2ShellWire.ts (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.core.protocol

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Decodes T3 Code's opt-in v1 shell wire compaction (`compactShell`) and snapshot string
 * interning (`ids` from `compactIds`) into full `JsonObject` shapes before row parsing.
 * Older servers omit both markers and pass through untouched.
 */
object ShellWire {
    private val snapshotEmptyArrayKeys = listOf("projects", "threads", "archivedThreads")
    private val projectInternKeys = listOf("id", "workspaceRoot")
    private val threadInternKeys = listOf(
        "id",
        "projectId",
        "providerInstanceId",
        "branch",
        "worktreePath",
        "activeProviderThreadId",
        "latestRunId",
        "activeRunId",
    )

    private val threadNullKeys = listOf(
        "branch",
        "worktreePath",
        "forkedFrom",
        "activeProviderThreadId",
        "latestRunId",
        "latestRunRequestedAt",
        "latestRunStartedAt",
        "latestRunCompletedAt",
        "activeRunId",
        "activityRunStartedAt",
        "activityRunStatus",
        "lastError",
        "lastErrorClass",
        "lastErrorCode",
        "usageLimitResetAt",
        "pendingRuntimeRequest",
        "latestVisibleMessage",
        "latestUserMessageAt",
        "latestUserAuthoredMessageAt",
        "goal",
        "archivedAt",
        "settledOverride",
        "settledAt",
        "unsettledAt",
        "snoozedUntil",
        "snoozedAt",
        "limitRecovery",
        "pinnedAt",
        "autoSettleDisabledAt",
        "pinOrderKey",
        "lastResultAt",
        "lastVisitedAt",
        "opens",
        "titleRegeneration",
        "lastTitleRegeneration",
        "deletedAt",
    )

    private val threadValueDefaults = listOf(
        "createdBy" to JsonPrimitive("user"),
        "creationSource" to JsonPrimitive("web"),
        "runtimeMode" to JsonPrimitive("full-access"),
        "interactionMode" to JsonPrimitive("default"),
        "latestRunStopRequested" to JsonPrimitive(false),
        "latestRunBackgroundWake" to JsonPrimitive(false),
        "blockedOnThreadWait" to JsonPrimitive(false),
        "status" to JsonPrimitive("idle"),
        "pendingGuestMessageCount" to JsonPrimitive(0),
        "hasActionableProposedPlan" to JsonPrimitive(false),
        "itemCount" to JsonPrimitive(0),
    )

    private val threadEmptyArrayKeys = listOf(
        "pendingBackgroundTasks",
        "providerInstanceHistory",
    )

    private val lineageNullKeys = listOf("parentThreadId", "relationshipToParent")

    /**
     * Expands `ids` and `compactShell: true` on a shell stream item (`snapshot`, `project.updated`,
     * `thread.updated`), stripping the wire markers. Returns [item] unchanged when neither marker
     * is present; throws [IllegalArgumentException] on unsupported `compactShell` versions or
     * malformed/out-of-bounds `ids` references.
     */
    fun expandStreamItem(item: JsonObject): JsonObject {
        return when (item.string("kind")) {
            "snapshot" -> expandSnapshotStreamItem(item)
            "project.updated" -> expandRowStreamItem(item, "project", ::expandProjectShell)
            "thread.updated" -> expandRowStreamItem(item, "thread", ::expandThreadShell)
            else -> item
        }
    }

    private fun expandSnapshotStreamItem(item: JsonObject): JsonObject {
        val compactShell = parseCompactShellMarker(item)
        val hasIds = "ids" in item
        if (!hasIds && !compactShell) return item
        val ids = if (hasIds) parseIdTable(item["ids"]) else emptyList()
        val snapshot = item["snapshot"] as? JsonObject
        val out = item.toMutableMap()
        out.remove("compactShell")
        out.remove("ids")
        if (snapshot != null) {
            var expanded = if (hasIds) expandSnapshotStrings(snapshot, ids) else snapshot
            if (compactShell) expanded = expandSnapshotContainer(expanded)
            out["snapshot"] = expanded
        }
        return JsonObject(out)
    }

    private fun expandRowStreamItem(
        item: JsonObject,
        key: String,
        expandRow: (JsonObject) -> JsonObject,
    ): JsonObject {
        if (!parseCompactShellMarker(item)) return item
        val out = item.toMutableMap()
        out.remove("compactShell")
        (out[key] as? JsonObject)?.let { out[key] = expandRow(it) }
        return JsonObject(out)
    }

    private fun parseCompactShellMarker(item: JsonObject): Boolean {
        if ("compactShell" !in item) return false
        val primitive = item["compactShell"] as? JsonPrimitive
        if (primitive != null && !primitive.isString && primitive.booleanOrNull == true) return true
        throw IllegalArgumentException("Unsupported compactShell marker")
    }

    private fun parseIdTable(raw: JsonElement?): List<String> {
        val array = raw as? JsonArray ?: throw IllegalArgumentException("Invalid ids table")
        return array.map { entry ->
            val primitive = entry as? JsonPrimitive
            if (primitive != null && primitive.isString) primitive.content
            else throw IllegalArgumentException("Non-string entry in ids table")
        }
    }

    private fun resolveString(value: JsonElement?, ids: List<String>): JsonElement? {
        if (value == null || value is JsonNull) return value
        val primitive = value as? JsonPrimitive ?: return value
        if (primitive.isString) return primitive
        val index = primitive.longOrNull?.takeIf { !primitive.isString && primitive.content == it.toString() }
            ?: throw IllegalArgumentException("Invalid idTable reference")
        if (index < 0 || index >= ids.size) {
            throw IllegalArgumentException("Out-of-bounds idTable index: $index")
        }
        return JsonPrimitive(ids[index.toInt()])
    }

    private fun expandModelSelection(selection: JsonObject, ids: List<String>): JsonObject {
        val out = selection.toMutableMap()
        if ("instanceId" in out) out["instanceId"] = resolveString(out["instanceId"], ids)!!
        if ("model" in out) out["model"] = resolveString(out["model"], ids)!!
        return JsonObject(out)
    }

    private fun expandProjectStrings(project: JsonObject, ids: List<String>): JsonObject {
        val out = project.toMutableMap()
        for (key in projectInternKeys) {
            if (key in out) out[key] = resolveString(out[key], ids)!!
        }
        (out["defaultModelSelection"] as? JsonObject)?.let {
            out["defaultModelSelection"] = expandModelSelection(it, ids)
        }
        return JsonObject(out)
    }

    private fun expandThreadStrings(thread: JsonObject, ids: List<String>): JsonObject {
        val out = thread.toMutableMap()
        for (key in threadInternKeys) {
            if (key in out) out[key] = resolveString(out[key], ids)!!
        }
        (out["modelSelection"] as? JsonObject)?.let {
            out["modelSelection"] = expandModelSelection(it, ids)
        }
        (out["lineage"] as? JsonObject)?.let { lineage ->
            val expandedLineage = lineage.toMutableMap()
            if ("parentThreadId" in expandedLineage) {
                expandedLineage["parentThreadId"] = resolveString(expandedLineage["parentThreadId"], ids)!!
            }
            if ("rootThreadId" in expandedLineage) {
                expandedLineage["rootThreadId"] = resolveString(expandedLineage["rootThreadId"], ids)!!
            }
            out["lineage"] = JsonObject(expandedLineage)
        }
        (out["providerInstanceHistory"] as? JsonArray)?.let { history ->
            out["providerInstanceHistory"] = JsonArray(history.map { resolveString(it, ids)!! })
        }
        return JsonObject(out)
    }

    private fun expandCountsStrings(entries: JsonArray, ids: List<String>): JsonArray =
        JsonArray(entries.map { entry ->
            val obj = entry as? JsonObject ?: return@map entry
            if ("projectId" !in obj) return@map obj
            val out = obj.toMutableMap()
            out["projectId"] = resolveString(out["projectId"], ids)!!
            JsonObject(out)
        })

    private fun expandSnapshotStrings(container: JsonObject, ids: List<String>): JsonObject {
        val out = container.toMutableMap()
        (out["projects"] as? JsonArray)?.let { projects ->
            out["projects"] = JsonArray(projects.map { if (it is JsonObject) expandProjectStrings(it, ids) else it })
        }
        (out["threads"] as? JsonArray)?.let { threads ->
            out["threads"] = JsonArray(threads.map { if (it is JsonObject) expandThreadStrings(it, ids) else it })
        }
        (out["archivedThreads"] as? JsonArray)?.let { archived ->
            out["archivedThreads"] = JsonArray(archived.map { if (it is JsonObject) expandThreadStrings(it, ids) else it })
        }
        (out["olderSettled"] as? JsonObject)?.let { older ->
            (older["counts"] as? JsonArray)?.let { counts ->
                val expandedOlder = older.toMutableMap()
                expandedOlder["counts"] = expandCountsStrings(counts, ids)
                out["olderSettled"] = JsonObject(expandedOlder)
            }
        }
        (out["counts"] as? JsonArray)?.let { counts ->
            out["counts"] = expandCountsStrings(counts, ids)
        }
        return JsonObject(out)
    }

    private fun expandSnapshotContainer(container: JsonObject): JsonObject {
        val out = container.toMutableMap()
        for (key in snapshotEmptyArrayKeys) {
            if (key !in out) out[key] = JsonArray(emptyList())
        }
        (out["projects"] as? JsonArray)?.let { projects ->
            out["projects"] = JsonArray(projects.map { if (it is JsonObject) expandProjectShell(it) else it })
        }
        (out["threads"] as? JsonArray)?.let { threads ->
            out["threads"] = JsonArray(threads.map { if (it is JsonObject) expandThreadShell(it) else it })
        }
        (out["archivedThreads"] as? JsonArray)?.let { archived ->
            out["archivedThreads"] = JsonArray(archived.map { if (it is JsonObject) expandThreadShell(it) else it })
        }
        return JsonObject(out)
    }

    private fun expandProjectShell(row: JsonObject): JsonObject {
        val out = row.toMutableMap()
        if ("defaultModelSelection" !in out) out["defaultModelSelection"] = JsonNull
        if ("scripts" !in out) out["scripts"] = JsonArray(emptyList())
        if ("updatedAt" !in out) {
            val createdAt = (out["createdAt"] as? JsonPrimitive)?.takeIf { it.isString }
            if (createdAt != null) out["updatedAt"] = createdAt
        }
        return JsonObject(out)
    }

    private fun expandThreadShell(row: JsonObject): JsonObject {
        val out = row.toMutableMap()
        for (key in threadNullKeys) {
            if (key !in out) out[key] = JsonNull
        }
        for ((key, fallback) in threadValueDefaults) {
            if (key !in out) out[key] = fallback
        }
        for (key in threadEmptyArrayKeys) {
            if (key !in out) out[key] = JsonArray(emptyList())
        }
        if ("providerInstanceId" !in out) {
            val instanceId = ((out["modelSelection"] as? JsonObject)?.get("instanceId") as? JsonPrimitive)
                ?.takeIf { it.isString }
            if (instanceId != null) out["providerInstanceId"] = instanceId
        }
        if ("visibleItemCount" !in out) {
            val itemCount = (out["itemCount"] as? JsonPrimitive)?.takeIf { !it.isString && it.longOrNull != null }
            if (itemCount != null) out["visibleItemCount"] = itemCount
        }
        if ("updatedAt" !in out) {
            val baseline = (out["settledAt"] as? JsonPrimitive)?.takeIf { it.isString }
                ?: (out["createdAt"] as? JsonPrimitive)?.takeIf { it.isString }
            if (baseline != null) out["updatedAt"] = baseline
        }
        val threadId = (out["id"] as? JsonPrimitive)?.takeIf { it.isString }
        val existingLineage = out["lineage"]
        if (existingLineage == null) {
            if (threadId != null) {
                out["lineage"] = JsonObject(
                    mapOf(
                        "parentThreadId" to JsonNull,
                        "relationshipToParent" to JsonNull,
                        "rootThreadId" to threadId,
                    ),
                )
            }
        } else if (existingLineage is JsonObject) {
            val lineage = existingLineage.toMutableMap()
            for (key in lineageNullKeys) {
                if (key !in lineage) lineage[key] = JsonNull
            }
            if ("rootThreadId" !in lineage && threadId != null) {
                lineage["rootThreadId"] = threadId
            }
            out["lineage"] = JsonObject(lineage)
        }
        return JsonObject(out)
    }
}
