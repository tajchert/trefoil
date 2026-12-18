/*
 * Sparse settings wire adapted from T3 Code's `encodeSparseServerSettings`, `decodeSparseServerSettings`,
 * `applyServerSettingsWirePatch` (packages/contracts/src/settings.ts) and `canonicalJsonDigest`
 * (packages/contracts/src/canonicalDigest.ts) at 53262fd9d93, MIT.
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.core.session

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * Upstream `SERVER_SETTINGS_DEFAULTS_DIGEST` at 53262fd9d93: `canonicalJsonDigest({defaults, nested, legacy})` of
 * [ENCODED_DEFAULT_SERVER_SETTINGS_JSON], [SPARSE_NESTED_SETTINGS_KEYS] (sorted) and [LEGACY_PROJECT_OVERRIDE_KEYS].
 * The server sends sparse settings only when a client echoes exactly its own digest, so a server with other defaults
 * keeps sending full settings and these pinned defaults are never applied to it.
 */
internal const val SERVER_SETTINGS_DEFAULTS_DIGEST = "2bd44d3be6f0d002"

/** Keys whose defaults are stripped per sub-key, not as a whole object. */
internal val SPARSE_NESTED_SETTINGS_KEYS: List<String> =
    listOf("storageCleanup", "agentFeedback", "cloudSpeechCredentials", "observability", "sourceControlWritingStyle")

/** Legacy per-project maps derived from `projectSettingsOverrides`, sent only when they differ from the derived value. */
internal val LEGACY_PROJECT_OVERRIDE_KEYS: List<String> =
    listOf("projectAgentBrowserAccessOverrides", "projectAutoPullOverrides", "projectScriptOverrides")

/** Which `projectSettingsOverrides[projectId]` field each legacy map mirrors. */
private val LEGACY_SOURCE_FIELDS = mapOf(
    "projectAgentBrowserAccessOverrides" to "enableAgentBrowserAccess",
    "projectAutoPullOverrides" to "defaultAutoPull",
    "projectScriptOverrides" to "defaultProjectScripts",
)

internal val ENCODED_DEFAULT_SERVER_SETTINGS: JsonObject by lazy { Json.parseToJsonElement(ENCODED_DEFAULT_SERVER_SETTINGS_JSON).jsonObject }

/** Sparse server settings ↔ the full JSON form a server without `sparseSettings` sends. */
internal object SparseServerSettings {
    /** Upstream `hydrateSparseEncodedServerSettings` + schema decoding defaults: the full settings of [sparse]. */
    fun hydrate(sparse: JsonObject): JsonObject {
        val defaults = ENCODED_DEFAULT_SERVER_SETTINGS
        val out = LinkedHashMap<String, JsonElement>(defaults)
        for ((key, value) in sparse) {
            val defaultValue = defaults[key]
            out[key] = if (key in SPARSE_NESTED_SETTINGS_KEYS && value is JsonObject && defaultValue is JsonObject) {
                JsonObject(defaultValue + value)
            } else value
        }
        val derived = deriveLegacy(sparse["projectSettingsOverrides"])
        for (key in LEGACY_PROJECT_OVERRIDE_KEYS) {
            val value = derived.getValue(key)
            if (key !in sparse && value.isNotEmpty()) out[key] = value
        }
        return JsonObject(out)
    }

    /** Upstream `stripDefaultEncodedServerSettings`: [full] without the values its defaults (or derivations) give. */
    fun strip(full: JsonObject): JsonObject {
        val defaults = ENCODED_DEFAULT_SERVER_SETTINGS
        val derived = deriveLegacy(full["projectSettingsOverrides"])
        val out = LinkedHashMap<String, JsonElement>()
        for ((key, value) in full) {
            if (key in LEGACY_PROJECT_OVERRIDE_KEYS) {
                if (value != derived.getValue(key)) out[key] = value
                continue
            }
            val defaultValue = defaults[key]
            if (key in SPARSE_NESTED_SETTINGS_KEYS && value is JsonObject && defaultValue is JsonObject) {
                val nested = value.filter { (subKey, subValue) -> subValue != defaultValue[subKey] }
                if (nested.isNotEmpty()) out[key] = JsonObject(nested)
                continue
            }
            if (value != defaultValue) out[key] = value
        }
        return JsonObject(out)
    }

    /**
     * Upstream `applyServerSettingsWirePatch`: [current] (full) with `payload.reset` keys back at their defaults and
     * `payload.set` keys replaced whole, as full settings. Null when [patch] is not a `{set, reset?}` object.
     */
    fun applyPatch(current: JsonObject, patch: JsonObject): JsonObject? {
        val set = patch["set"] as? JsonObject ?: return null
        val reset = (patch["reset"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }.orEmpty()
        val next = LinkedHashMap<String, JsonElement>(strip(current))
        reset.forEach(next::remove)
        next.putAll(set)
        return hydrate(JsonObject(next))
    }

    private fun deriveLegacy(projectSettingsOverrides: JsonElement?): Map<String, JsonObject> {
        val maps = LEGACY_PROJECT_OVERRIDE_KEYS.associateWith { LinkedHashMap<String, JsonElement>() }
        (projectSettingsOverrides as? JsonObject)?.forEach { (projectId, entry) ->
            val fields = entry as? JsonObject ?: return@forEach
            for ((key, field) in LEGACY_SOURCE_FIELDS) fields[field]?.let { maps.getValue(key)[projectId] = it }
        }
        return maps.mapValues { JsonObject(it.value) }
    }
}

/** Upstream `canonicalJsonDigest`: FNV-1a 64 over each UTF-16 unit (low byte, then high byte) of canonical JSON. */
internal fun canonicalJsonDigest(value: JsonElement): String {
    val canonical = StringBuilder().also { canonicalize(value, it) }
    var hash = -0x340d631b7bdddcdbL // 0xcbf29ce484222325
    val prime = 0x100000001b3L
    for (char in canonical) {
        val code = char.code
        hash = (hash xor (code and 0xff).toLong()) * prime
        hash = (hash xor ((code ushr 8) and 0xff).toLong()) * prime
    }
    return hash.toULong().toString(16).padStart(16, '0')
}

private fun canonicalize(value: JsonElement, out: StringBuilder) {
    when (value) {
        is JsonNull -> out.append("null")
        is JsonPrimitive -> out.append(value.toString())
        is JsonArray -> {
            out.append('[')
            value.forEachIndexed { index, item -> if (index > 0) out.append(','); canonicalize(item, out) }
            out.append(']')
        }
        is JsonObject -> {
            out.append('{')
            value.keys.sorted().forEachIndexed { index, key ->
                if (index > 0) out.append(',')
                out.append(JsonPrimitive(key).toString()).append(':')
                canonicalize(value.getValue(key), out)
            }
            out.append('}')
        }
    }
}
