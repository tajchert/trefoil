/* Thread group ordering and row outlines adapted from T3 Code client-runtime `state/threadGroups.ts` (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.core.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import java.util.IdentityHashMap

/**
 * A group of related threads across projects and machines (T3 `ThreadGroup`).
 * Joined by [id] across environments; [Serializable] for the encrypted shell cache.
 */
@Serializable
data class ThreadGroup(
    val id: String,
    val name: String,
    /** T3 `ProjectIconOverride`, not drawn here; carried so that renaming or joining a group never drops it. */
    val icon: JsonObject? = null,
)

/** T3 `threadGroupName`: control characters become spaces, trimmed, at most 80 characters; null when nothing is left. */
fun threadGroupName(raw: String): String? =
    raw.map { if (it.isISOControl()) ' ' else it }.joinToString("").trim().take(80).trim().ifEmpty { null }

/**
 * The groups a thread can join (T3 `listedThreadGroups`): those with an unarchived, unsettled member, one entry per id
 * (preferring a member that has the icon), sorted by name.
 */
fun listedThreadGroups(threads: List<ThreadSummary>): List<ThreadGroup> =
    threadGroups(threads.filter { !it.archived && it.archivedAt == null && it.deletedAt == null }) { it.group }.values
        .filter { members -> members.any { it.settledOverride != "settled" } }
        .map { members -> members.firstNotNullOfOrNull { member -> member.group?.takeIf { it.icon != null } } ?: members[0].group!! }
        .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })

/** Outline metadata attached to grouped rows in a thread list section. */
data class ThreadGroupRow(
    val groupId: String,
    /** Group heading (`"<name>  ·  <count>"`) on the first member in the section; null on following members. */
    val heading: String?,
    val isLast: Boolean = false,
)

/** Groups [threads] by `group.id`, preserving each member's relative order. */
fun <T> threadGroups(threads: List<T>, groupOf: (T) -> ThreadGroup?): Map<String, List<T>> {
    val groups = LinkedHashMap<String, MutableList<T>>()
    for (thread in threads) {
        val group = groupOf(thread) ?: continue
        groups.getOrPut(group.id) { mutableListOf() }.add(thread)
    }
    return groups
}

/**
 * Keeps members of each group adjacent in [threads], placing each group at its first member's position
 * (T3 `adjacentGroupMembers`). Returns [threads] unchanged when no thread belongs to a group.
 */
fun <T> adjacentGroupMembers(threads: List<T>, groupOf: (T) -> ThreadGroup?): List<T> {
    val groups = threadGroups(threads, groupOf).toMutableMap()
    if (groups.isEmpty()) return threads
    val result = ArrayList<T>(threads.size)
    for (thread in threads) {
        val group = groupOf(thread)
        if (group == null) {
            result.add(thread)
        } else {
            val members = groups.remove(group.id)
            if (members != null) result.addAll(members)
        }
    }
    return result
}

fun adjacentGroupMembers(threads: List<ThreadSummary>): List<ThreadSummary> =
    adjacentGroupMembers(threads) { it.group }

/**
 * Builds per-row outline metadata for [threads] in a single list section (T3 `threadGroupRows`).
 * Keyed by object identity so duplicate ids across environments never collide.
 */
fun threadGroupRows(threads: List<ThreadSummary>): Map<ThreadSummary, ThreadGroupRow> {
    val groups = threadGroups(threads) { it.group }
    if (groups.isEmpty()) return emptyMap()
    val rows = IdentityHashMap<ThreadSummary, ThreadGroupRow>()
    for ((id, members) in groups) {
        val name = members[0].group!!.name
        val count = members.size
        members.forEachIndexed { index, thread ->
            rows[thread] = ThreadGroupRow(
                groupId = id,
                heading = if (index == 0) "$name  ·  $count" else null,
                isLast = index == members.lastIndex,
            )
        }
    }
    return rows
}
