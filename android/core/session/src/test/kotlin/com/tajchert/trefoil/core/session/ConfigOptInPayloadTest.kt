package com.tajchert.trefoil.core.session

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/**
 * Config-stream bytes with and without the opt-ins (sparse settings, model capability profiles, check-stamp and discovery
 * deltas), on a representative config: 4 providers x 12 models whose option descriptors repeat per provider, and the
 * sparse-settings fixture's non-default settings. [compactProfiles] is a test-only mirror of T3 Code's
 * `compactProviderModelCapabilities` @ 53262fd9d93 (MIT). Each case checks that the normalizer turns the opt-in event back
 * into exactly the legacy one; with `-Ptrefoil.perf=true` the sizes go to `build/perf/session-timing.txt`.
 */
class ConfigOptInPayloadTest {
    private val settingsFixture by lazy {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "protocol/fixtures/server-settings-sparse.json").isFile) dir = dir.parentFile
        Json.parseToJsonElement(File(dir!!, "protocol/fixtures/server-settings-sparse.json").readText()).jsonObject
    }

    @Test fun optInsCarryTheSameConfigInFewerBytes() {
        val settings = settingsFixture.getValue("full").jsonObject
        val providers = (0 until 4).map(::provider)
        val legacyConfig = buildJsonObject {
            put("environment", buildJsonObject { put("environmentId", "env-1"); put("serverVersion", "0.0.40") })
            put("cwd", "/Users/me/work")
            put("settings", settings)
            put("providers", JsonArray(providers))
            put("availableEditors", buildJsonArray { add("vscode"); add("cursor"); add("zed") })
            put("shellRevealInFileManager", true); put("shellRevealInFileManagerKind", "finder")
            put("remoteOpenTargets", JsonArray(emptyList()))
            put("directEndpoints", buildJsonArray { add(buildJsonObject { put("url", "https://laptop.tail.ts.net:3773"); put("kind", "tailnet") }) })
        }
        val legacySnapshot = event("snapshot") { put("config", legacyConfig) }
        val (compactProviders, profiles) = compactProfiles(providers)
        val compactConfig = JsonObject(legacyConfig - "settings" + mapOf(
            "sparseSettings" to SparseServerSettings.strip(settings),
            "providers" to JsonArray(compactProviders),
            "modelCapabilityProfiles" to profiles,
        ))
        val normalizer = ConfigStreamNormalizer()
        assertEquals(legacySnapshot, normalizer.normalize(event("compactSnapshot") { put("config", compactConfig) }))

        // A periodic provider check that only moves time stamps.
        val stamped = providers.map { JsonObject(it + ("checkedAt" to JsonPrimitive("2026-12-01T11:00:00.000Z"))) }
        val legacyStamps = event("providerStatuses") { put("payload", buildJsonObject { put("providers", JsonArray(stamped)) }) }
        val stampsDelta = event("checkStampsUpdated") {
            put("payload", buildJsonObject { put("providers", JsonArray(providers.map { buildJsonObject { put("instanceId", it.getValue("instanceId")); put("checkedAt", "2026-12-01T11:00:00.000Z") } })) })
        }
        // The client-side stamp event rebuilds the providers the legacy event carries.
        assertEquals(stamped, streamProviders(normalizer.normalize(stampsDelta)!!, providers))

        // Network discovery finishing: one more direct endpoint.
        val endpoints = buildJsonArray { add(buildJsonObject { put("url", "https://laptop.tail.ts.net:3773"); put("kind", "tailnet") }); add(buildJsonObject { put("url", "http://192.168.1.20:3773"); put("kind", "lan") }) }
        val legacyDiscovery = event("snapshot") { put("config", JsonObject(legacyConfig + mapOf("providers" to JsonArray(stamped), "directEndpoints" to endpoints))) }
        val discoveryDelta = event("discoveryUpdated") { put("payload", buildJsonObject { put("directEndpoints", endpoints) }) }
        assertEquals(legacyDiscovery, normalizer.normalize(discoveryDelta))

        // A one-key settings change.
        val patch = event("settingsPatched") { put("payload", buildJsonObject { put("set", buildJsonObject { put("threadGroupsEnabled", false) }) }) }
        val legacySettings = event("settingsUpdated") { put("payload", buildJsonObject { put("settings", JsonObject(settings + ("threadGroupsEnabled" to JsonPrimitive(false)))) }) }
        assertEquals(legacySettings, normalizer.normalize(patch))

        val rows = listOf(
            Triple("config snapshot", legacySnapshot, event("compactSnapshot") { put("config", compactConfig) }),
            Triple("provider check stamps", legacyStamps, stampsDelta),
            Triple("discovery update", legacyDiscovery, discoveryDelta),
            Triple("settings change", legacySettings, patch),
        )
        for ((_, legacy, optIn) in rows) assertTrue(optIn.toString().length < legacy.toString().length)
        if (System.getProperty("trefoil.perf") == "true") {
            val out = File("build/perf").apply { mkdirs() }.resolve("session-timing.txt")
            for ((name, legacy, optIn) in rows) {
                val before = legacy.toString().length; val after = optIn.toString().length
                val line = "PERF %-48s legacy=%d B opt-in=%d B (%.0f%%)".format("configStream bytes($name)", before, after, 100.0 * after / before)
                println(line); out.appendText(line + "\n")
            }
        }
    }

    private fun event(type: String, body: JsonObjectBuilder.() -> Unit) = buildJsonObject { put("version", 1); put("type", type); body() }

    private fun provider(index: Int): JsonObject {
        val effort = buildJsonObject {
            put("id", "reasoningEffort"); put("label", "Reasoning effort"); put("type", "select"); put("default", "medium")
            put("options", buildJsonArray { for (level in listOf("minimal", "low", "medium", "high", "xhigh")) add(buildJsonObject { put("value", level); put("label", level.replaceFirstChar(Char::uppercase)); put("description", "Spend $level effort on reasoning before answering.") }) })
        }
        val fast = buildJsonObject { put("id", "fastMode"); put("label", "Fast mode"); put("type", "boolean"); put("default", false); put("description", "Trade some quality for lower latency.") }
        val context = buildJsonObject { put("id", "contextWindow"); put("label", "Context window"); put("type", "select"); put("default", "200k"); put("options", buildJsonArray { add("200k"); add("1m") }) }
        val descriptors = buildJsonArray { add(effort); add(fast); if (index % 2 == 0) add(context) }
        return buildJsonObject {
            put("instanceId", "provider-$index"); put("driver", listOf("codex", "claudeAgent", "opencode", "cursor")[index]); put("enabled", true)
            put("status", "ready"); put("installed", true); put("version", "1.$index.0"); put("checkedAt", "2026-12-01T10:00:00.000Z")
            put("auth", buildJsonObject { put("status", "authenticated"); put("type", "subscription") })
            put("models", buildJsonArray {
                repeat(12) { m ->
                    add(buildJsonObject {
                        put("slug", "model-$index-$m"); put("name", "Model $index.$m"); put("isCustom", false)
                        put("capabilities", buildJsonObject { put("supportsImages", true); put("optionDescriptors", descriptors) })
                    })
                }
            })
        }
    }

    /** Upstream `compactProviderModelCapabilities` (top-level models; no workspace snapshots in this fixture). */
    private fun compactProfiles(providers: List<JsonObject>): Pair<List<JsonObject>, JsonObject> {
        val counts = LinkedHashMap<String, Int>()
        val byKey = HashMap<String, JsonElement>()
        for (provider in providers) for (model in provider.getValue("models").jsonArray) {
            val descriptors = model.jsonObject.getValue("capabilities").jsonObject["optionDescriptors"]?.jsonArray?.takeIf { it.isNotEmpty() } ?: continue
            val key = descriptors.toString()
            counts[key] = (counts[key] ?: 0) + 1; byKey.putIfAbsent(key, descriptors)
        }
        val ids = LinkedHashMap<String, String>()
        counts.filterValues { it >= 2 }.keys.forEachIndexed { i, key -> ids[key] = "p$i" }
        val profiles = JsonObject(ids.entries.associate { (key, id) -> id to byKey.getValue(key) })
        val compacted = providers.map { provider ->
            JsonObject(provider + ("models" to JsonArray(provider.getValue("models").jsonArray.map { element ->
                val model = element.jsonObject
                val capabilities = model.getValue("capabilities").jsonObject
                val id = capabilities["optionDescriptors"]?.toString()?.let(ids::get) ?: return@map model
                JsonObject(model + ("capabilities" to JsonObject(capabilities - "optionDescriptors" + ("optionProfileId" to JsonPrimitive(id)))))
            })))
        }
        return compacted to profiles
    }
}
