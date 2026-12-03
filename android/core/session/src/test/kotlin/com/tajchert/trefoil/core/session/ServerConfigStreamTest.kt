package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.HostPressureKind
import com.tajchert.trefoil.core.model.HostPressureLevel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ServerConfigStreamTest {
    private fun objects(json: String): List<JsonObject> = Json.parseToJsonElement(json).jsonArray.map { it.jsonObject }
    private fun event(json: String) = Json.parseToJsonElement(json).jsonObject

    private val held = objects("""[
        {"instanceId":"codex","driver":"codex","models":[{"slug":"sol"}],"slashCommands":[],"skills":[],"catalogDigest":"aaaa"},
        {"instanceId":"claude","driver":"claudeAgent","models":[{"slug":"opus"}]}
    ]""")

    @Test fun deltasKeepHeldListsTakeNewOnesAndFollowTheDeltaOrder() {
        val merged = applyProviderDeltas(held, objects("""[
            {"instanceId":"claude","driver":"claudeAgent","displayName":"Claude","models":[{"slug":"fable"}]},
            {"instanceId":"codex","driver":"codex","enabled":false,"catalogDigest":"bbbb"}
        ]"""))
        assertEquals(listOf("claude", "codex"), merged.map { it["instanceId"].toString().trim('"') })
        assertEquals(objects("""[{"slug":"fable"}]"""), merged[0]["models"]!!.jsonArray.map { it.jsonObject })
        assertEquals(held[0]["models"], merged[1]["models"])
        assertEquals(held[0]["slashCommands"], merged[1]["slashCommands"])
        assertEquals("\"bbbb\"", merged[1]["catalogDigest"].toString())
        assertEquals("false", merged[1]["enabled"].toString())
    }

    @Test fun aProviderMissingFromTheDeltaIsGoneAndOneNeverHeldWithoutModelsIsDropped() {
        val merged = applyProviderDeltas(held, objects("""[{"instanceId":"new","driver":"x"},{"instanceId":"fresh","driver":"y","models":[]}]"""))
        assertEquals(listOf("\"fresh\""), merged.map { it["instanceId"].toString() })
    }

    @Test fun streamEventsYieldTheirProviders() {
        assertEquals(held, streamProviders(event("""{"type":"snapshot","config":{"providers":${held}}}"""), emptyList()))
        assertEquals(held.take(1), streamProviders(event("""{"type":"providerStatuses","payload":{"providers":[${held[0]}]}}"""), held))
        assertEquals(held.take(1), streamProviders(event("""{"type":"providerStatusDeltas","payload":{"providers":[{"instanceId":"codex","driver":"codex","slashCommands":[],"skills":[],"catalogDigest":"aaaa"}]}}"""), held))
        assertNull("A snapshot without providers says nothing", streamProviders(event("""{"type":"snapshot","config":{}}"""), held))
        assertNull(streamProviders(event("""{"type":"settingsUpdated","payload":{"settings":{}}}"""), held))
        assertNull(streamProviders(event("""{"type":"providerStatusDeltas","payload":{"providers":"broken"}}"""), held))
    }

    @Test fun theSubscriptionAsksForTheSlimShapeAndNeverOmitsProviders() {
        assertEquals(setOf("workspaceSnapshotsOnDemand", "providerStatusDeltas", "omitKeybindings", "hostPressure"), SERVER_CONFIG_SUBSCRIPTION_INPUT.keys)
        assertNull(SERVER_CONFIG_SUBSCRIPTION_INPUT["omitProviders"])
    }

    @Test fun providerCommandsAndUserInvocableSkillsAreParsedPerEnabledInstance() {
        val providers = objects("""[
            {
                "instanceId":"antigravity",
                "enabled":true,
                "models":[],
                "slashCommands":[
                    {"name":"compact","description":"Compact conversation context"},
                    {"name":"/plan","input":{"hint":"Describe what to plan"}},
                    {"name":"compact","description":"Duplicate ignored"}
                ],
                "skills":[
                    {"name":"run-workflow","shortDescription":"Run workflow script","enabled":true,"scope":"user"},
                    {"name":"disabled-skill","enabled":false},
                    {"name":"agent-only","enabled":true,"userInvocable":false}
                ]
            },
            {
                "instanceId":"disabled",
                "enabled":false,
                "models":[],
                "slashCommands":[{"name":"ignored"}],
                "skills":[]
            }
        ]""")
        val catalog = catalogProviderCommands(providers)
        assertEquals(setOf("antigravity"), catalog.keys)
        val agy = catalog.getValue("antigravity")
        assertEquals(listOf("compact", "plan"), agy.slashCommands.map { it.name })
        assertEquals("Compact conversation context", agy.slashCommands[0].description)
        assertEquals("Describe what to plan", agy.slashCommands[1].inputHint)
        assertEquals(listOf("run-workflow"), agy.skills.map { it.name })
        assertEquals("Run workflow script", agy.skills[0].shortDescription)
    }

    @Test fun hostPressureParsesLeniently() {
        val full = parseHostPressure(event("""{"memory":"severe","cpu":"elevated","io":"none","disk":"severe","diskFreeBytes":4096,
            "heaviestAgents":[{"threadId":"t1","agent":"claude","memoryBytes":2048,"cpuCores":1.5},{"threadId":null,"agent":"codex","memoryBytes":1,"cpuCores":null},{"agent":""},{"agent":"x","threadId":"t2"}],
            "severeSince":{"memory":123,"disk":456,"cpu":"bad"}}"""))!!
        assertEquals(HostPressureLevel.Severe, full.memory); assertEquals(HostPressureLevel.Elevated, full.cpu)
        assertEquals(HostPressureLevel.None, full.io); assertEquals(4096L, full.diskFreeBytes)
        assertEquals(listOf("t1", null, "t2"), full.heaviestAgents.map { it.threadId })
        assertEquals(1.5, full.heaviestAgents[0].cpuCores!!, 0.0); assertNull(full.heaviestAgents[1].cpuCores)
        assertEquals(mapOf(HostPressureKind.Memory to 123L, HostPressureKind.Disk to 456L), full.severeSince)
        // An older server omits the episodes, an additive level reads as none, unknown keys are ignored.
        val old = parseHostPressure(event("""{"memory":"severe","cpu":"future","io":"none","disk":"none","diskFreeBytes":null,"heaviestAgents":[],"extra":1}"""))!!
        assertNull(old.severeSince); assertNull(old.diskFreeBytes); assertEquals(HostPressureLevel.None, old.cpu)
        assertNull("Not a pressure", parseHostPressure(event("""{"unrelated":true}""")))
        assertNull(parseHostPressure(null))
    }
}
