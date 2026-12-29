/*
 * Adapted from T3 Code's `expandCompactServerConfig`, `expandProviderModelCapabilities`,
 * `applyServerProviderCheckStamps` (packages/contracts/src/server.ts) and `expandServerConfigStreamEvent` /
 * `discoveryUpdated` projection (packages/client-runtime/src/state/serverConfigProjection.ts) at 53262fd9d93, MIT.
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.protocol.string
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Turns the compact `subscribeServerConfig` events of the [SERVER_CONFIG_SUBSCRIPTION_INPUT] opt-ins back into the
 * legacy shapes an older server sends, so [T3Client] handles one form:
 *
 * - `compactSnapshot` (`modelCapabilityProfiles`, `sparseSettings`) → `snapshot` with inline option descriptors and
 *   full settings;
 * - `providerStatuses` / `providerStatusDeltas` with `modelCapabilityProfiles` → the same event, profiles expanded;
 * - `settingsPatched` (`sparseSettings`) → `settingsUpdated` with the patched full settings;
 * - `checkStampsUpdated` (`checkStampDeltas`) → [PROVIDER_CHECK_STAMPS_EVENT] with just the restamped providers
 *   (dropped when nothing moved), which only replace their held copies: no catalog rebuild;
 * - `discoveryUpdated` (`discoveryDeltas`) → `snapshot` of the held config with the discovered fields, which is what
 *   an older server sends for late discovery.
 *
 * Every other event passes through untouched, and every passing event also updates the held config. One instance per
 * subscription: a new stream starts from its own first snapshot. An event that cannot be rebuilt (a patch or delta
 * before any snapshot, a malformed payload) is dropped rather than guessed at; the next snapshot restores the state.
 */
internal class ConfigStreamNormalizer {
    /** The last full config (legacy shape) this stream described, with its later settings and providers. */
    private var config: JsonObject? = null
    /** The stream's providers, tracked across deltas like [T3Client]'s own copy, fully expanded. */
    private var providers: List<JsonObject> = emptyList()

    fun normalize(event: JsonObject): JsonObject? {
        val normalized = when (event.string("type")) {
            "compactSnapshot" -> {
                val compact = event["config"] as? JsonObject ?: return null
                snapshotEvent(expandCompactServerConfig(compact) ?: return null)
            }
            "providerStatuses", "providerStatusDeltas" -> withExpandedProviders(event)
            "settingsPatched" -> {
                val settings = config?.get("settings") as? JsonObject ?: return null
                val patched = SparseServerSettings.applyPatch(settings, event["payload"] as? JsonObject ?: return null) ?: return null
                buildJsonObject {
                    put("version", event["version"] ?: JsonPrimitive(1))
                    put("type", "settingsUpdated")
                    put("payload", buildJsonObject { put("settings", patched) })
                }
            }
            "checkStampsUpdated" -> {
                val stamps = ((event["payload"] as? JsonObject)?.get("providers") as? JsonArray)?.mapNotNull { it as? JsonObject }
                if (stamps.isNullOrEmpty() || config == null) return null
                val next = applyServerProviderCheckStamps(providers, stamps)
                if (next === providers) return null
                // Only the providers whose check times moved: the client swaps them in without rebuilding the list.
                val stamped = next.filterIndexed { index, provider -> provider !== providers[index] }
                buildJsonObject {
                    put("version", event["version"] ?: JsonPrimitive(1))
                    put("type", PROVIDER_CHECK_STAMPS_EVENT)
                    put("payload", buildJsonObject { put("providers", JsonArray(stamped)) })
                }
            }
            "discoveryUpdated" -> {
                val held = config ?: return null
                snapshotEvent(applyDiscovery(held, event["payload"] as? JsonObject ?: return null))
            }
            else -> event
        }
        track(normalized)
        return normalized
    }

    private fun snapshotEvent(config: JsonObject) = buildJsonObject {
        put("version", 1)
        put("type", "snapshot")
        put("config", config)
    }

    /** Keeps [config] and [providers] equal to what the legacy events so far describe. */
    private fun track(event: JsonObject) {
        when (event.string("type")) {
            "snapshot" -> (event["config"] as? JsonObject)?.let { snapshot ->
                config = snapshot
                providers = (snapshot["providers"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
            }
            "settingsUpdated" -> ((event["payload"] as? JsonObject)?.get("settings") as? JsonObject)?.let { settings ->
                config = config?.let { JsonObject(it + ("settings" to settings)) }
            }
            "hostPressureUpdated" -> (event["payload"] as? JsonObject)?.let { pressure ->
                config = config?.let { JsonObject(it + ("hostPressure" to pressure)) }
            }
            "providerStatuses", "providerStatusDeltas", PROVIDER_CHECK_STAMPS_EVENT -> streamProviders(event, providers)?.let { next ->
                providers = next
                config = config?.let { JsonObject(it + ("providers" to JsonArray(next))) }
            }
        }
    }

    private fun withExpandedProviders(event: JsonObject): JsonObject {
        val payload = event["payload"] as? JsonObject ?: return event
        if ("modelCapabilityProfiles" !in payload) return event
        val profiles = payload["modelCapabilityProfiles"] as? JsonObject
        val list = (payload["providers"] as? JsonArray)?.mapNotNull { it as? JsonObject } ?: return event
        val expanded = JsonObject(payload - "modelCapabilityProfiles" + ("providers" to JsonArray(expandProviderModelCapabilities(list, profiles))))
        return JsonObject(event + ("payload" to expanded))
    }
}

/** Upstream `expandCompactServerConfig`: null when [compact] carries neither settings form. */
internal fun expandCompactServerConfig(compact: JsonObject): JsonObject? {
    val settings = (compact["sparseSettings"] as? JsonObject)?.let(SparseServerSettings::hydrate)
        ?: compact["settings"] as? JsonObject
        ?: return null
    val providers = (compact["providers"] as? JsonArray)?.mapNotNull { it as? JsonObject }
    val rest = compact - "sparseSettings" - "modelCapabilityProfiles" - "keybindingsOverridesOnly"
    val out = LinkedHashMap<String, JsonElement>(rest)
    out["settings"] = settings
    if (providers != null) out["providers"] = JsonArray(expandProviderModelCapabilities(providers, compact["modelCapabilityProfiles"] as? JsonObject))
    return JsonObject(out)
}

/**
 * Upstream `expandProviderModelCapabilities`: each model (also in `workspaceSnapshots[].models`) whose
 * `capabilities.optionProfileId` names a profile gets `optionDescriptors` back; an unknown id is just dropped.
 */
internal fun expandProviderModelCapabilities(providers: List<JsonObject>, profiles: JsonObject?): List<JsonObject> {
    if (profiles == null) return providers
    fun expandModels(models: JsonArray): JsonArray = JsonArray(models.map { element ->
        val model = element as? JsonObject ?: return@map element
        val capabilities = model["capabilities"] as? JsonObject ?: return@map element
        val profileId = (capabilities["optionProfileId"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return@map element
        val rest = capabilities - "optionProfileId"
        val descriptors = profiles[profileId]
        JsonObject(model + ("capabilities" to JsonObject(if (descriptors != null) rest + ("optionDescriptors" to descriptors) else rest)))
    })
    return providers.map { provider ->
        val out = LinkedHashMap<String, JsonElement>(provider)
        (provider["models"] as? JsonArray)?.let { out["models"] = expandModels(it) }
        (provider["workspaceSnapshots"] as? JsonArray)?.let { snapshots ->
            out["workspaceSnapshots"] = JsonArray(snapshots.map { element ->
                val snapshot = element as? JsonObject ?: return@map element
                val models = snapshot["models"] as? JsonArray ?: return@map element
                JsonObject(snapshot + ("models" to expandModels(models)))
            })
        }
        JsonObject(out)
    }
}

/**
 * Upstream `applyServerProviderCheckStamps`: each stamped provider takes the stamp's `checkedAt`, and its usage limits'
 * and version advisory's when the stamp names one and the provider has that object. Returns [previous] itself when no
 * time moved.
 */
internal fun applyServerProviderCheckStamps(previous: List<JsonObject>, stamps: List<JsonObject>): List<JsonObject> {
    val byInstance = stamps.associateBy { it.string("instanceId") }
    var changed = false
    val next = previous.map { provider ->
        val stamp = byInstance[provider.string("instanceId")] ?: return@map provider
        val out = LinkedHashMap<String, JsonElement>(provider)
        stamp["checkedAt"]?.takeUnless { it is JsonNull }?.let { out["checkedAt"] = it }
        fun restamp(key: String, stampKey: String) {
            val value = stamp[stampKey] ?: return
            val nested = provider[key] as? JsonObject ?: return
            if (nested["checkedAt"] != value) out[key] = JsonObject(nested + ("checkedAt" to value))
        }
        restamp("usageLimits", "usageLimitsCheckedAt")
        restamp("versionAdvisory", "versionAdvisoryCheckedAt")
        if (out == provider) provider else { changed = true; JsonObject(out) }
    }
    return if (changed) next else previous
}

/** Upstream `discoveryUpdated` projection: editors carry the reveal fields with them; other fields replace whole. */
internal fun applyDiscovery(config: JsonObject, payload: JsonObject): JsonObject {
    val out = LinkedHashMap<String, JsonElement>(config)
    payload["availableEditors"]?.let { editors ->
        out.remove("shellRevealInFileManager"); out.remove("shellRevealInFileManagerKind")
        out["availableEditors"] = editors
        payload["shellRevealInFileManager"]?.let { out["shellRevealInFileManager"] = it }
        payload["shellRevealInFileManagerKind"]?.let { out["shellRevealInFileManagerKind"] = it }
    }
    payload["refusedUpdates"]?.let { out["refusedUpdates"] = it }
    payload["remoteOpenTargets"]?.let { out["remoteOpenTargets"] = it }
    payload["directEndpoints"]?.let { out["directEndpoints"] = it }
    return JsonObject(out)
}
