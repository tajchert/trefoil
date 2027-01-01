package com.tajchert.trefoil.core.model

import kotlin.math.abs

// Adapted from T3 Code (MIT): packages/shared/src/model.ts (getProviderOptionCurrentValue),
// packages/shared/src/model.ts (settleProviderOptionConflicts, compatibleProviderOptionSelections),
// packages/client-runtime/src/modelTraits.ts and state/threadExecution.ts (REASONING_EFFORT_OPTION_IDS).

/** T3 Fast mode: the boolean descriptor with this id. */
const val FAST_MODE_OPTION_ID = "fastMode"

/** T3 `REASONING_EFFORT_OPTION_IDS` plus `thinking`: a select with one of these ids is the reasoning control. */
val REASONING_OPTION_IDS: Set<String> = setOf("reasoningEffort", "effort", "reasoning", "variant", "reasoning_effort", "thinking_level", "thinking")

/** T3 `variant`: a thread selection without an explicit variant has no known current value. */
const val VARIANT_OPTION_ID = "variant"

/**
 * Current value of [d] for this model (T3 `getProviderOptionCurrentValue`): the explicit value in
 * [explicit] (of the descriptor's type), else the descriptor's `currentValue`, else (select only) the
 * `isDefault` choice. A toggle with neither is null (unknown), not false; a select may also be null.
 * [threadSelection] true resolves a thread's stored selection, where a `variant` without an explicit
 * value is null, like upstream. Drafts keep the default resolution. A value the model cannot run with
 * the others reads as the one it moves to ([validOptions]).
 */
fun ModelOption.resolvedOptionValue(d: ModelOptionDescriptor, explicit: ModelOptionValues, threadSelection: Boolean = false): Any? {
    val value = unsettledOptionValue(d, explicit, threadSelection) ?: return null
    return if (conflicts().isEmpty()) value else settledValues(explicit, emptySet(), threadSelection)[d.id] ?: value
}

private fun ModelOption.unsettledOptionValue(d: ModelOptionDescriptor, explicit: ModelOptionValues, threadSelection: Boolean): Any? = when (d) {
    is ModelOptionDescriptor.Select -> (explicit[d.id] as? String)
        ?: if (threadSelection && d.id == VARIANT_OPTION_ID) null else d.currentValue ?: d.choices.firstOrNull { it.isDefault }?.id
    is ModelOptionDescriptor.Toggle -> (explicit[d.id] as? Boolean) ?: d.currentValue
}

/**
 * True when this model offers [value] for option [id]: a selectable choice (prompt-injected values
 * such as "ultrathink" are never sent as options), or a Boolean for a toggle.
 */
fun ModelOption.offersOptionValue(id: String, value: Any): Boolean = when (val d = descriptor(id)) {
    is ModelOptionDescriptor.Select -> value is String && d.selectableChoices.any { it.id == value }
    is ModelOptionDescriptor.Toggle -> value is Boolean
    null -> false
}

/**
 * Throws [IllegalArgumentException] with a user-facing message when this model does not offer
 * [value] for option [id]; nothing should be sent then.
 */
fun ModelOption.requireOptionValue(id: String, value: Any) {
    val d = requireNotNull(descriptor(id)) { "$label has no option \"$id\"" }
    require(offersOptionValue(id, value)) { "${d.label} does not offer this value for $label" }
}

/**
 * The entries of [options] this model offers; the rest are dropped (for example after a model change).
 * Options the model cannot run together move to the nearest value it can, and each moved one is written
 * out: [picked] keep their value first, then the other [options], then defaults.
 */
fun ModelOption.validOptions(options: ModelOptionValues, picked: Set<String> = emptySet()): ModelOptionValues {
    val offered = options.filter { (id, value) -> offersOptionValue(id, value) }
    if (conflicts().isEmpty()) return offered
    val settled = settledValues(offered, picked, threadSelection = false)
    return offered + descriptors.mapNotNull { d ->
        val value = settled[d.id] ?: return@mapNotNull null
        (d.id to value).takeIf { value != unsettledOptionValue(d, offered, false) }
    }
}

/** [options] after the user picks [value] for [id]: the pick stays and what cannot run with it moves. */
fun ModelOption.pickOptionValue(options: ModelOptionValues, id: String, value: Any): ModelOptionValues =
    validOptions(options + (id to value), picked = setOf(id))

private fun ModelOption.conflicts(): List<Pair<ModelOptionConflict, ModelOptionConflict>> =
    descriptors.filterIsInstance<ModelOptionDescriptor.Select>().flatMap { d ->
        d.choices.flatMap { choice -> choice.conflictsWith.map { ModelOptionConflict(d.id, choice.id) to it } }
    }

/** Current value of every option after conflicts are settled (T3 `settleProviderOptionConflicts`); ties go to the one listed first. */
private fun ModelOption.settledValues(explicit: ModelOptionValues, picked: Set<String>, threadSelection: Boolean): Map<String, Any> {
    val conflicts = conflicts()
    val settled = mutableMapOf<String, Any>()
    for (d in descriptors.sortedBy { if (it.id in picked) 0 else if (it.id in explicit) 1 else 2 }) {
        val value = unsettledOptionValue(d, explicit, threadSelection) ?: continue
        fun fits(candidate: Any) = conflicts.none { (left, right) ->
            (left.id == d.id && left.value == candidate && settled[right.id] == right.value) ||
                (right.id == d.id && right.value == candidate && settled[left.id] == left.value)
        }
        settled[d.id] = if (fits(value)) value else valuesByDistance(d, value).firstOrNull(::fits) ?: value
    }
    return settled
}

/** The values of [d], nearest to [value] first. A lower choice wins a tie. */
private fun valuesByDistance(d: ModelOptionDescriptor, value: Any): List<Any> = when (d) {
    is ModelOptionDescriptor.Toggle -> listOf(value != true)
    is ModelOptionDescriptor.Select -> {
        val from = d.choices.indexOfFirst { it.id == value }
        d.selectableChoices.sortedBy { abs(d.choices.indexOf(it) - from) }.map { it.id }
    }
}
