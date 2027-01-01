package com.tajchert.trefoil.core.model

import org.junit.Assert.*
import org.junit.Test

class ModelOptionsTest {
    private val effort = ModelOptionDescriptor.Select("effort", "Effort", choices = listOf(
        ModelOptionChoice("low", "Low"), ModelOptionChoice("high", "High", isDefault = true), ModelOptionChoice("ultrathink", "Ultrathink"),
    ), promptInjectedValues = listOf("ultrathink"), isReasoning = true)
    private val fast = ModelOptionDescriptor.Toggle("fastMode", "Fast mode")
    private val model = ModelOption("claude", "opus", "Opus", descriptors = listOf(ModelOptionDescriptor.Select("other", "Other", choices = emptyList()), effort, fast))

    @Test fun helpersFindReasoningAndFastMode() {
        assertEquals(effort, model.reasoning)
        assertEquals(fast, model.fastMode)
        assertEquals(listOf("low", "high"), effort.selectableChoices.map { it.id })
        assertNull(ModelOption("codex", "gpt-5").reasoning)
        assertNull(ModelOption("codex", "gpt-5").fastMode)
    }

    @Test fun resolvedValueFollowsExplicitThenCurrentThenDefault() {
        assertEquals("low", model.resolvedOptionValue(effort, mapOf("effort" to "low")))
        assertEquals("max", model.resolvedOptionValue(effort.copy(currentValue = "max"), emptyMap()))
        assertEquals("low", model.resolvedOptionValue(effort.copy(currentValue = "max"), mapOf("effort" to "low")))
        assertEquals("high", model.resolvedOptionValue(effort, emptyMap()))
        assertEquals("A value of the wrong type is ignored", "high", model.resolvedOptionValue(effort, mapOf("effort" to true)))
        assertNull(model.resolvedOptionValue(effort.copy(choices = listOf(ModelOptionChoice("low", "Low"))), emptyMap()))
        assertNull("An unset toggle is unknown, not off", model.resolvedOptionValue(fast, emptyMap()))
        assertEquals(true, model.resolvedOptionValue(fast.copy(currentValue = true), emptyMap()))
        assertEquals(false, model.resolvedOptionValue(fast.copy(currentValue = true), mapOf("fastMode" to false)))
    }

    @Test fun threadVariantWithoutExplicitValueIsUnknown() {
        val variant = ModelOptionDescriptor.Select("variant", "Variant", choices = listOf(ModelOptionChoice("fast", "Fast", isDefault = true), ModelOptionChoice("deep", "Deep")), currentValue = "deep")
        val m = ModelOption("opencode", "x", descriptors = listOf(variant))
        assertNull(m.resolvedOptionValue(variant, emptyMap(), threadSelection = true))
        assertEquals("fast", m.resolvedOptionValue(variant, mapOf("variant" to "fast"), threadSelection = true))
        assertEquals("Drafts keep the default resolution", "deep", m.resolvedOptionValue(variant, emptyMap()))
        assertEquals("deep", m.resolvedOptionValue(variant.copy(id = "effort"), emptyMap(), threadSelection = true))
    }

    @Test fun offeredValuesAreValidated() {
        assertTrue(model.offersOptionValue("effort", "low"))
        assertFalse(model.offersOptionValue("effort", "extreme"))
        assertFalse(model.offersOptionValue("effort", true))
        assertTrue(model.offersOptionValue("fastMode", true))
        assertFalse(model.offersOptionValue("fastMode", "true"))
        assertFalse(model.offersOptionValue("missing", "x"))
        assertFalse("Prompt-injected values are not options", model.offersOptionValue("effort", "ultrathink"))
        assertEquals(emptyMap<String, Any>(), model.validOptions(mapOf("effort" to "ultrathink")))
        assertThrows(IllegalArgumentException::class.java) { model.requireOptionValue("effort", "extreme") }
        assertThrows(IllegalArgumentException::class.java) { model.requireOptionValue("missing", "x") }
        assertEquals(mapOf("effort" to "low"), model.validOptions(mapOf("effort" to "low", "fastMode" to "yes", "gone" to "x")))
    }

    private val thinkingOff = listOf(ModelOptionConflict("thinking", false))
    private val capped = ModelOptionDescriptor.Select("effort", "Effort", choices = listOf(
        ModelOptionChoice("low", "Low", isDefault = true), ModelOptionChoice("high", "High"),
        ModelOptionChoice("xhigh", "Extra High", conflictsWith = thinkingOff), ModelOptionChoice("max", "Max", conflictsWith = thinkingOff),
    ), isReasoning = true)
    private val thinking = ModelOptionDescriptor.Toggle("thinking", "Thinking", currentValue = true)
    private val cursor = ModelOption("cursor", "m", descriptors = listOf(capped, thinking))

    @Test fun aPickMovesTheOptionItCannotRunWithToTheNearestValue() {
        val both = mapOf<String, Any>("effort" to "max", "thinking" to false)
        assertEquals(mapOf("effort" to "max", "thinking" to true), cursor.validOptions(both, picked = setOf("effort")))
        assertEquals(mapOf("effort" to "high", "thinking" to false), cursor.validOptions(both, picked = setOf("thinking")))
        assertEquals("Without a pick the first listed option wins", mapOf("effort" to "max", "thinking" to true), cursor.validOptions(both))
        assertEquals(mapOf("effort" to "high", "thinking" to false), cursor.pickOptionValue(mapOf("effort" to "max"), "thinking", false))
        assertEquals(mapOf("effort" to "max", "thinking" to true), cursor.pickOptionValue(mapOf("thinking" to false), "effort", "max"))
        assertEquals("Compatible values are left alone", mapOf("effort" to "low", "thinking" to false), cursor.pickOptionValue(mapOf("thinking" to false), "effort", "low"))
    }

    @Test fun selectedValuesOutrankDefaults() {
        assertEquals("A moved default is written out", mapOf("thinking" to false), cursor.validOptions(mapOf("thinking" to false)))
        val maxByDefault = ModelOption("cursor", "m", descriptors = listOf(capped.copy(currentValue = "max"), thinking))
        assertEquals(mapOf("thinking" to false, "effort" to "high"), maxByDefault.validOptions(mapOf("thinking" to false)))
        assertEquals("high", maxByDefault.resolvedOptionValue(capped.copy(currentValue = "max"), mapOf("thinking" to false)))
        assertEquals(false, cursor.resolvedOptionValue(thinking, mapOf("thinking" to false)))
        assertEquals("What cannot run is not shown as on", false, ModelOption("cursor", "m", descriptors = listOf(capped.copy(currentValue = "max"), thinking.copy(currentValue = false)))
            .resolvedOptionValue(thinking, mapOf("effort" to "low")))
        assertEquals(true, cursor.resolvedOptionValue(thinking.copy(currentValue = false), mapOf("effort" to "max")))
    }

    @Test fun modelsCompareByInstanceAndSlug() {
        assertTrue(model.sameModelAs(ModelOption("claude", "opus")))
        assertFalse(model.sameModelAs(ModelOption("claude", "sonnet")))
        assertFalse(model.sameModelAs(ModelOption("other", "opus")))
        assertFalse(model.sameModelAs(null))
    }

    @Test fun newThreadEnvModeFollowsProjectThenServerThenLocal() {
        val state = ClientState(projectDefaults = mapOf("wt" to NewThreadDefaults(envMode = ThreadEnvMode.Worktree), "model" to NewThreadDefaults(runtimeMode = RuntimeMode.Auto)))
        assertEquals(ThreadEnvMode.Local, state.newThreadSettings(null).envMode)
        assertEquals(ThreadEnvMode.Local, state.newThreadSettings("model").envMode)
        assertEquals(ThreadEnvMode.Worktree, state.newThreadSettings("wt").envMode)
        val server = state.copy(defaultThreadEnvMode = ThreadEnvMode.Worktree, projectDefaults = state.projectDefaults + ("local" to NewThreadDefaults(envMode = ThreadEnvMode.Local)))
        assertEquals(ThreadEnvMode.Worktree, server.newThreadSettings(null).envMode)
        assertEquals(ThreadEnvMode.Worktree, server.newThreadSettings("model").envMode)
        assertEquals("A project override wins over the server default", ThreadEnvMode.Local, server.newThreadSettings("local").envMode)
    }

    @Test fun newThreadsNeverDefaultToAHiddenModel() {
        val hidden = ModelOption("codex", "hidden")
        val visible = ModelOption("codex", "visible")
        val custom = ModelOption("codex", "mine", isCustom = true)
        fun state(models: List<ModelOption>, configured: String? = null, vararg hiddenSlugs: String) = ClientState(models = models,
            defaultModelSelection = configured?.let { ModelDefault("codex", it) }, modelPreferences = ModelPreferences(hiddenModels = mapOf("codex" to hiddenSlugs.toSet())))
        assertEquals(visible, state(listOf(hidden, visible), null, "hidden").newThreadSettings(null).model)
        assertEquals("A hidden configured default is skipped", visible, state(listOf(visible, hidden), "hidden", "hidden").newThreadSettings(null).model)
        val project = state(listOf(visible, hidden), null, "hidden").copy(projectDefaults = mapOf("p" to NewThreadDefaults(model = ModelDefault("codex", "hidden"))))
        assertEquals(visible, project.newThreadSettings("p").model)
        assertEquals("Custom models stay selectable", custom, state(listOf(custom, visible), null, "mine").newThreadSettings(null).model)
        assertEquals("All hidden", hidden, state(listOf(hidden), null, "hidden").newThreadSettings(null).model)
    }

    @Test fun defaultableModelsDropHiddenOnesUnlessCustomOrNothingIsLeft() {
        val hidden = ModelOption("codex", "hidden")
        val custom = ModelOption("codex", "mine", isCustom = true)
        val visible = ModelOption("codex", "visible")
        val preferences = ModelPreferences(hiddenModels = mapOf("codex" to setOf("hidden", "mine")))
        assertEquals(listOf(custom, visible), ClientState(models = listOf(hidden, custom, visible), modelPreferences = preferences).defaultableModels())
        assertEquals(listOf(hidden), ClientState(models = listOf(hidden), modelPreferences = preferences).defaultableModels())
    }

    @Test fun threadEnvModeWireLiterals() {
        assertEquals(ThreadEnvMode.Local, ThreadEnvMode.fromWire("local"))
        assertEquals(ThreadEnvMode.Worktree, ThreadEnvMode.fromWire("worktree"))
        assertNull(ThreadEnvMode.fromWire("cloud"))
        assertNull(ThreadEnvMode.fromWire(null))
    }
}
