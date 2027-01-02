/* Thread handoff wire parsing adapted from T3 Code contracts `orchestrationV2.ts`, `rpc.ts` and `environment.ts` (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.protocol.*
import kotlinx.serialization.json.*

private fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
private fun JsonObject.literalTrue(key: String): Boolean = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true

/**
 * The thread/shell `handoff` (T3 `OrchestrationV2ThreadHandoff`). Absent, malformed or an unknown state reads as no move,
 * so an older server, or a newer one with a state this client does not know, leaves the thread writable as before.
 */
internal fun threadHandoff(value: JsonElement?): ThreadHandoff? {
    val handoff = value as? JsonObject ?: return null
    val state = when (handoff.text("state")) {
        "pending" -> HandoffState.Pending
        "departing" -> HandoffState.Departing
        "departed" -> HandoffState.Departed
        "failed" -> HandoffState.Failed
        else -> return null
    }
    val environmentId = handoff.text("environmentId") ?: return null
    return ThreadHandoff(
        state = state,
        handoffId = handoff.text("handoffId").orEmpty(),
        environmentId = environmentId,
        label = handoff.text("label") ?: environmentId,
        projectId = handoff.text("projectId"),
        threadId = if (state == HandoffState.Departed) handoff.text("threadId") else null,
        lastError = if (state == HandoffState.Failed) handoff.text("lastError") ?: "The move failed." else null,
    )
}

/** The shell `captain`. Absent, null or without `promotedAt` reads as no captain. */
internal fun threadCaptain(value: JsonElement?): ThreadCaptain? {
    val role = value as? JsonObject ?: return null
    return ThreadCaptain(role.text("promotedAt") ?: return null, role.text("status"))
}

/** The shell `movedFrom`: the thread this one continues. Absent or malformed reads as none. */
internal fun threadMovedFrom(value: JsonElement?): ThreadTarget? {
    val source = value as? JsonObject ?: return null
    return ThreadTarget(source.text("environmentId") ?: return null, source.text("threadId") ?: return null)
}

/** A `handoff_request` turn item; [visibility] is its projected row's (`local`, `inherited`, `synthetic`), when known. */
internal fun handoffRequest(item: JsonObject, threadId: String, visibility: String?): HandoffRequest? {
    if (item.string("type") != "handoff_request") return null
    val status = when (item.text("handoffStatus")) {
        "pending" -> HandoffRequestStatus.Pending
        "accepted" -> HandoffRequestStatus.Accepted
        "declined" -> HandoffRequestStatus.Declined
        "cancelled" -> HandoffRequestStatus.Cancelled
        else -> return null
    }
    return HandoffRequest(
        itemId = item.string("sourceItemId").ifBlank { item.string("id") },
        threadId = item.text("sourceThreadId") ?: item.text("threadId") ?: threadId,
        status = status,
        environmentId = item.text("environmentId"), label = item.text("label"), projectId = item.text("projectId"),
        acceptedEnvironmentId = item.text("acceptedEnvironmentId"), acceptedLabel = item.text("acceptedLabel"),
        acceptedHandoffId = item.text("acceptedHandoffId"), failure = item.text("failure"),
        inherited = visibility != null && visibility != "local",
    )
}

/**
 * T3 `offersLinkedEnvironments` plus `threadImport`: the server links environments, has linking on, and can move threads.
 * Any of them absent (older servers) hides every handoff action.
 */
internal fun threadHandoffSupported(config: JsonObject): Boolean {
    val capabilities = config.obj("environment").obj("capabilities")
    return capabilities.literalTrue("peerLinks") && capabilities.literalTrue("threadImport") &&
        config.obj("settings").literalTrue("linkedEnvironmentsEnabled")
}

/** `threadHandoff.options` success. Malformed rows are skipped. */
internal fun threadHandoffOptions(value: JsonElement): List<ThreadHandoffOption> =
    ((value as? JsonObject)?.get("options") as? JsonArray).orEmpty().mapNotNull { element ->
        val option = element as? JsonObject ?: return@mapNotNull null
        val environmentId = option.text("environmentId") ?: return@mapNotNull null
        ThreadHandoffOption(
            environmentId = environmentId,
            label = option.text("label") ?: environmentId,
            projectId = option.text("projectId"),
            reason = option.text("reason"),
            projectSelectionRequired = option.literalTrue("projectSelectionRequired"),
            projectChoices = (option["projectChoices"] as? JsonArray).orEmpty().mapNotNull { choice ->
                val project = choice as? JsonObject ?: return@mapNotNull null
                val id = project.text("id") ?: return@mapNotNull null
                HandoffProjectChoice(id, project.text("title") ?: id, project.text("workspaceRoot").orEmpty())
            },
        )
    }

/** `threadHandoff.start` payload; [projectId] and [turnItemId] are sent only when set. */
internal fun threadHandoffStartPayload(threadId: String, environmentId: String, projectId: String?, turnItemId: String?): JsonObject = buildJsonObject {
    put("threadId", threadId)
    put("environmentId", environmentId)
    projectId?.let { put("projectId", it) }
    turnItemId?.let { put("turnItemId", it) }
}

/**
 * `threadHandoff.cancel` payload: with [turnItemId] it declines that request; without, it keeps a pending move here.
 * [handoffId], when known, limits it to that move so a stale dismiss cannot end a newer one.
 */
internal fun threadHandoffCancelPayload(threadId: String, turnItemId: String?, handoffId: String? = null): JsonObject = buildJsonObject {
    put("threadId", threadId)
    turnItemId?.let { put("turnItemId", it) }
    handoffId?.let { put("handoffId", it) }
}
