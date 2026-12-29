package com.tajchert.trefoil.core.session

/* Agent (provider) update wire (`protocol/SERVER_UPDATE.md`), adapted from T3 Code (MIT):
 * packages/contracts/src/server.ts (ServerProviderVersionAdvisory, ServerProviderUpdateState, ServerProviderUpdateInput,
 * ServerProviderUpdateError) and apps/web/src/components/ProviderUpdateLaunchNotification.logic.ts
 * (getProviderUpdateRunOutcome). Copyright (c) 2026 T3 Tools Inc. See protocol/T3-LICENSE.txt.
 */

import com.tajchert.trefoil.core.model.ProviderUpdateState
import com.tajchert.trefoil.core.model.ProviderVersionAdvisory
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private val ADVISORY_STATUSES = setOf("unknown", "current", "behind_latest")
private val UPDATE_STATUSES = setOf("idle", "queued", "running", "succeeded", "failed", "unchanged")
/** T3 `ServerProviderUpdateState.output` max length. */
private const val MAX_OUTPUT_CHARS = 10_000
private const val MAX_REASON_CHARS = 300

private fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
private fun JsonObject.advisoryFlag(key: String): Boolean? = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull

/** `ServerProvider.versionAdvisory`; null when absent, not an object, or of an unknown status (lenient, like T3 additive fields). */
internal fun providerVersionAdvisory(value: JsonElement?): ProviderVersionAdvisory? {
    val advisory = value as? JsonObject ?: return null
    val status = advisory.text("status")?.takeIf { it in ADVISORY_STATUSES } ?: return null
    return ProviderVersionAdvisory(
        status = status,
        currentVersion = advisory.text("currentVersion"),
        latestVersion = advisory.text("latestVersion"),
        updateCommand = advisory.text("updateCommand"),
        // T3 decodes a missing `canUpdate` as false.
        canUpdate = advisory.advisoryFlag("canUpdate") == true,
        canInstallVersion = advisory.advisoryFlag("canInstallVersion") == true,
        checkedAt = advisory.text("checkedAt"),
        message = advisory.text("message"),
        checkFailed = advisory.advisoryFlag("checkFailed") == true,
    )
}

/** `ServerProvider.updateState`; null when absent, not an object, or of an unknown status. [output] is cut to 10 000 chars. */
internal fun providerUpdateState(value: JsonElement?): ProviderUpdateState? {
    val state = value as? JsonObject ?: return null
    val status = state.text("status")?.takeIf { it in UPDATE_STATUSES } ?: return null
    return ProviderUpdateState(
        status = status,
        startedAt = state.text("startedAt"),
        finishedAt = state.text("finishedAt"),
        message = state.text("message"),
        output = (state["output"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }?.take(MAX_OUTPUT_CHARS),
    )
}

/** T3 `ServerProviderUpdateInput {provider, instanceId?, targetVersion?}`; Trefoil always names the instance. */
internal fun providerUpdatePayload(driver: String, instanceId: String, targetVersion: String?): JsonObject = buildJsonObject {
    put("provider", driver)
    put("instanceId", instanceId)
    targetVersion?.trim()?.takeIf { it.isNotEmpty() }?.let { put("targetVersion", it) }
}

/** The reason of a typed `ServerProviderUpdateError`, or an `EnvironmentAuthorizationError` message. */
internal fun providerUpdateRefusal(error: JsonObject?): String? {
    error ?: return null
    val text = when (error.text("_tag")) {
        "ServerProviderUpdateError" -> error.text("reason")
        "EnvironmentAuthorizationError" -> error.text("message") ?: "This session may not update agents on this machine."
        else -> null
    }
    return text?.take(MAX_REASON_CHARS)
}

/** How a `server.updateProvider` success ended for [instanceId] (T3 `getProviderUpdateRunOutcome`). */
internal sealed interface ProviderUpdateOutcome {
    data object Updated : ProviderUpdateOutcome
    data class Failed(val reason: String) : ProviderUpdateOutcome
}

/**
 * T3 `ServerProviderUpdatedPayload {providers}`: [instanceId]'s `updateState` `succeeded` is an update; anything else
 * (failed, unchanged, idle, missing) is a failure with the state's message, or "Provider update did not finish.".
 * Null when the reply is not that payload.
 */
internal fun providerUpdateOutcome(reply: JsonElement?, instanceId: String): ProviderUpdateOutcome? {
    val providers = ((reply as? JsonObject)?.get("providers") as? JsonArray) ?: return null
    val provider = providers.firstNotNullOfOrNull { (it as? JsonObject)?.takeIf { p -> p.text("instanceId") == instanceId } }
    val state = providerUpdateState(provider?.get("updateState"))
    return if (state?.status == "succeeded") ProviderUpdateOutcome.Updated
    else ProviderUpdateOutcome.Failed(state?.message?.take(MAX_REASON_CHARS) ?: PROVIDER_UPDATE_DID_NOT_FINISH)
}

internal const val PROVIDER_UPDATE_DID_NOT_FINISH = "Provider update did not finish."
internal const val PROVIDER_UPDATE_NOT_SENT = "Wait for a fresh connection to this machine; the agent update was not sent."
internal const val PROVIDER_UPDATE_UNKNOWN = "The server did not confirm the agent update; its outcome is unknown. Its status shows when it finishes."
internal const val PROVIDER_UPDATE_FAILED = "The agent could not be updated on this machine."
