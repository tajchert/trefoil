package com.tajchert.trefoil.core.session

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ServerConfigOptInsTest {
    private fun fixture(name: String): JsonObject {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "protocol/fixtures/$name").isFile) dir = dir.parentFile
        return Json.parseToJsonElement(File(dir ?: error("Fixture $name not found"), "protocol/fixtures/$name").readText()).jsonObject
    }
    private fun json(value: String) = Json.parseToJsonElement(value).jsonObject
    private val settings by lazy { fixture("server-settings-sparse.json") }
    private fun JsonObject.obj(key: String) = getValue(key).jsonObject
    private fun JsonObject.objects(key: String) = getValue(key).jsonArray.map { it.jsonObject }

    @Test fun subscriptionOptsIntoEveryConfigDeltaWithThePinnedDigest() {
        val input = SERVER_CONFIG_SUBSCRIPTION_INPUT
        for (flag in listOf("modelCapabilityProfiles", "sparseSettings", "checkStampDeltas", "discoveryDeltas")) {
            assertEquals(flag, JsonPrimitive(true), input[flag])
        }
        assertEquals(JsonPrimitive("59f5bf0070abf919"), input["settingsDefaultsDigest"])
    }

    @Test fun pinnedDefaultsHashToTheUpstreamDigest() {
        val digest = canonicalJsonDigest(buildJsonObject {
            put("defaults", ENCODED_DEFAULT_SERVER_SETTINGS)
            put("nested", JsonArray(SPARSE_NESTED_SETTINGS_KEYS.sorted().map(::JsonPrimitive)))
            put("legacy", JsonArray(LEGACY_PROJECT_OVERRIDE_KEYS.map(::JsonPrimitive)))
        })
        assertEquals(SERVER_SETTINGS_DEFAULTS_DIGEST, digest)
    }

    @Test fun digestHashesUtf16UnitsLikeUpstream() {
        // FNV-1a 64 of "{}" over UTF-16 code units (low, high byte), as upstream's canonicalJsonDigest.
        assertEquals(16, canonicalJsonDigest(JsonObject(emptyMap())).length)
        assertNotEquals(canonicalJsonDigest(json("""{"a":"é"}""")), canonicalJsonDigest(json("""{"a":"e"}""")))
        assertEquals(canonicalJsonDigest(json("""{"b":1,"a":[2,{"d":null,"c":true}]}""")), canonicalJsonDigest(json("""{"a":[2,{"c":true,"d":null}],"b":1}""")))
    }

    @Test fun sparseSettingsHydrateToExactlyTheFullEffectiveSettings() {
        val full = settings.obj("full")
        val sparse = settings.obj("sparse")
        assertEquals(full, SparseServerSettings.hydrate(sparse))
        assertEquals(sparse, SparseServerSettings.strip(full))
        assertEquals(ENCODED_DEFAULT_SERVER_SETTINGS, SparseServerSettings.hydrate(JsonObject(emptyMap())))
        assertEquals(JsonObject(emptyMap()), SparseServerSettings.strip(ENCODED_DEFAULT_SERVER_SETTINGS))
    }

    @Test fun settingsPatchMatchesUpstreamNextSettings() {
        val next = SparseServerSettings.applyPatch(settings.obj("full"), settings.obj("patch"))
        assertEquals(settings.obj("nextFull"), next)
        assertNull(SparseServerSettings.applyPatch(settings.obj("full"), json("""{"reset":["threadGroupsEnabled"]}""")))
    }

    @Test fun compactSnapshotExpandsToTheLegacySnapshot() {
        val event = ConfigStreamNormalizer().normalize(fixture("server-config-compact.json"))!!
        assertEquals("snapshot", event["type"]?.jsonPrimitive?.content)
        val config = event.obj("config")
        assertEquals(settings.obj("full"), config.obj("settings"))
        for (key in listOf("sparseSettings", "modelCapabilityProfiles", "keybindingsOverridesOnly")) assertFalse(key, key in config)
        val models = config.objects("providers").single().objects("models")
        assertEquals(json("""{"supportsImages":true,"optionDescriptors":[{"id":"reasoningEffort","type":"select","options":["low","medium","high"]}]}"""), models[0].obj("capabilities"))
        assertEquals(JsonObject(emptyMap()), models[1].obj("capabilities"))
        assertEquals(JsonPrimitive("/work"), config["cwd"])
    }

    @Test fun olderServerEventsPassThroughUnchanged() {
        val normalizer = ConfigStreamNormalizer()
        val snapshot = json("""{"version":1,"type":"snapshot","config":{"settings":{"defaultRuntimeMode":"full-access"},"providers":[]}}""")
        assertSame(snapshot, normalizer.normalize(snapshot))
        val updated = json("""{"version":1,"type":"settingsUpdated","payload":{"settings":{"defaultRuntimeMode":"approval-required"}}}""")
        assertSame(updated, normalizer.normalize(updated))
        val providers = json("""{"version":1,"type":"providerStatuses","payload":{"providers":[{"instanceId":"a","models":[]}]}}""")
        assertSame(providers, normalizer.normalize(providers))
        val unknown = json("""{"version":1,"type":"somethingNew","payload":{}}""")
        assertSame(unknown, normalizer.normalize(unknown))
    }

    @Test fun deltasBeforeAnySnapshotAreDropped() {
        val normalizer = ConfigStreamNormalizer()
        assertNull(normalizer.normalize(json("""{"version":1,"type":"settingsPatched","payload":{"set":{"threadGroupsEnabled":true}}}""")))
        assertNull(normalizer.normalize(json("""{"version":1,"type":"checkStampsUpdated","payload":{"providers":[{"instanceId":"codex-1","checkedAt":"x"}]}}""")))
        assertNull(normalizer.normalize(json("""{"version":1,"type":"discoveryUpdated","payload":{"availableEditors":[]}}""")))
    }

    @Test fun settingsPatchedBecomesFullSettingsUpdated() {
        val normalizer = ConfigStreamNormalizer()
        normalizer.normalize(fixture("server-config-compact.json"))
        val patch = settings.obj("patch")
        val event = normalizer.normalize(buildJsonObject { put("version", 1); put("type", "settingsPatched"); put("payload", patch) })!!
        assertEquals("settingsUpdated", event["type"]?.jsonPrimitive?.content)
        assertEquals(settings.obj("nextFull"), event.obj("payload").obj("settings"))
        // A second patch applies on top of the first.
        val reset = normalizer.normalize(json("""{"version":1,"type":"settingsPatched","payload":{"set":{},"reset":["defaultThreadEnvMode"]}}"""))!!
        assertEquals(ENCODED_DEFAULT_SERVER_SETTINGS["defaultThreadEnvMode"], reset.obj("payload").obj("settings")["defaultThreadEnvMode"])
        assertEquals(JsonPrimitive(30), reset.obj("payload").obj("settings").obj("storageCleanup")["worktreeAfterDays"])
    }

    @Test fun checkStampsRestampProvidersAndDropNoOps() {
        val normalizer = ConfigStreamNormalizer()
        normalizer.normalize(fixture("server-config-compact.json"))
        val event = normalizer.normalize(json("""{"version":1,"type":"checkStampsUpdated","payload":{"providers":[
            {"instanceId":"codex-1","checkedAt":"2026-12-01T11:00:00.000Z","usageLimitsCheckedAt":"2026-12-01T11:00:01.000Z","versionAdvisoryCheckedAt":null},
            {"instanceId":"unknown","checkedAt":"2026-12-01T11:00:00.000Z"}]}}"""))!!
        assertEquals("Only the restamped provider, swapped in without a list rebuild", PROVIDER_CHECK_STAMPS_EVENT, event["type"]?.jsonPrimitive?.content)
        val provider = event.obj("payload").objects("providers").single()
        assertEquals("codex-1", provider["instanceId"]?.jsonPrimitive?.content)
        assertEquals(JsonPrimitive("2026-12-01T11:00:00.000Z"), provider["checkedAt"])
        assertEquals(JsonPrimitive("2026-12-01T11:00:01.000Z"), provider.obj("usageLimits")["checkedAt"])
        assertFalse("versionAdvisory" in provider)
        // Expanded capabilities survive the restamp.
        assertTrue("optionDescriptors" in provider.objects("models")[0].obj("capabilities"))
        // The client side swaps it in by instance id and keeps every other provider and the order.
        val held = listOf(JsonObject(mapOf("instanceId" to JsonPrimitive("other"))), JsonObject(mapOf("instanceId" to JsonPrimitive("codex-1"))))
        assertEquals(listOf(held[0], provider), streamProviders(event, held))
        // The same stamps again change nothing, so no event.
        assertNull(normalizer.normalize(json("""{"version":1,"type":"checkStampsUpdated","payload":{"providers":[{"instanceId":"codex-1","checkedAt":"2026-12-01T11:00:00.000Z"}]}}""")))
    }

    @Test fun discoveryUpdateBecomesSnapshotWithLatestStreamState() {
        val normalizer = ConfigStreamNormalizer()
        normalizer.normalize(fixture("server-config-compact.json"))
        normalizer.normalize(json("""{"version":1,"type":"settingsPatched","payload":{"set":{"threadGroupsEnabled":false}}}"""))
        normalizer.normalize(json("""{"version":1,"type":"hostPressureUpdated","payload":{"level":"high"}}"""))
        normalizer.normalize(json("""{"version":1,"type":"providerStatusDeltas","payload":{"providers":[{"instanceId":"codex-1","driver":"codex","status":"error","models":[]}]}}"""))
        val event = normalizer.normalize(json("""{"version":1,"type":"discoveryUpdated","payload":{"availableEditors":["zed"],"directEndpoints":[{"url":"https://laptop.example"}],"refusedUpdates":[{"targetVersion":"0.38.0","reason":"old launcher"}]}}"""))!!
        assertEquals("snapshot", event["type"]?.jsonPrimitive?.content)
        val config = event.obj("config")
        assertEquals(json("""{"a":["zed"]}""")["a"], config["availableEditors"])
        assertFalse("shellRevealInFileManager" in config)
        assertFalse("shellRevealInFileManagerKind" in config)
        assertEquals(JsonArray(emptyList()), config["remoteOpenTargets"])
        assertEquals(1, config.getValue("directEndpoints").jsonArray.size)
        assertEquals(1, config.getValue("refusedUpdates").jsonArray.size)
        assertEquals(JsonPrimitive(false), config.obj("settings")["threadGroupsEnabled"])
        assertEquals(json("""{"level":"high"}"""), config.obj("hostPressure"))
        assertEquals(JsonPrimitive("error"), config.objects("providers").single()["status"])
    }

    @Test fun discoveryKeepsRevealFieldsWhenEditorsCarryThem() {
        val config = json("""{"availableEditors":["vscode"],"shellRevealInFileManager":true,"remoteOpenTargets":[1]}""")
        val next = applyDiscovery(config, json("""{"availableEditors":["vscode","zed"],"shellRevealInFileManager":false,"shellRevealInFileManagerKind":"files"}"""))
        assertEquals(JsonPrimitive(false), next["shellRevealInFileManager"])
        assertEquals(JsonPrimitive("files"), next["shellRevealInFileManagerKind"])
        assertEquals(config["remoteOpenTargets"], next["remoteOpenTargets"])
        assertEquals(config, applyDiscovery(config, json("""{}""")))
    }

    @Test fun providerEventsWithProfilesAreExpanded() {
        val event = ConfigStreamNormalizer().normalize(json("""{"version":1,"type":"providerStatuses","payload":{
            "modelCapabilityProfiles":{"p":[{"id":"x"}]},
            "providers":[{"instanceId":"a","models":[{"slug":"m","capabilities":{"optionProfileId":"p"}}],
              "workspaceSnapshots":[{"cwd":"/w","models":[{"slug":"n","capabilities":{"optionProfileId":"p"}}]}]}]}}"""))!!
        val payload = event.obj("payload")
        assertFalse("modelCapabilityProfiles" in payload)
        val provider = payload.objects("providers").single()
        val expected = json("""{"optionDescriptors":[{"id":"x"}]}""")
        assertEquals(expected, provider.objects("models").single().obj("capabilities"))
        assertEquals(expected, provider.objects("workspaceSnapshots").single().objects("models").single().obj("capabilities"))
    }
}
