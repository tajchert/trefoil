/* Thread group edits adapted from T3 Code client-runtime `state/threadGroups.ts` and `state/threadGroupEditor.ts` (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.*
import kotlinx.serialization.json.*
import kotlin.coroutines.cancellation.CancellationException

/** One thread's part of a bulk change: sent once, as its own command. */
sealed interface ThreadWrite {
    val target: ThreadTarget

    data class Action(override val target: ThreadTarget, val action: ThreadAction, val value: String? = null) : ThreadWrite

    /** [group] null removes the thread from its group; [expected] is the membership the user saw, checked by the server. */
    data class Group(override val target: ThreadTarget, val group: ThreadGroup?, val expected: ThreadGroup?) : ThreadWrite
}

enum class ThreadWriteOutcome {
    /** Refused here or by the server: nothing changed. */
    Failed,
    /** Sent, but no answer arrived: it may or may not have applied. */
    Unknown,
    /** The connection ended first: never sent, and not sent later. */
    NotSent,
}

data class ThreadWriteFailure(val target: ThreadTarget, val outcome: ThreadWriteOutcome)

/** Sends [writes] in order, each exactly once; returns those that did not go through. Nothing follows a lost connection. */
internal suspend fun sendThreadWrites(
    writes: List<ThreadWrite>, connected: () -> Boolean, send: suspend (ThreadWrite) -> Unit,
): List<ThreadWriteFailure> = writes.mapNotNull { write -> threadWriteFailure(write.target, connected) { send(write) } }

/** Runs [send] for [target] once, unless the connection is gone; null when it went through. */
internal suspend fun threadWriteFailure(target: ThreadTarget, connected: () -> Boolean, send: suspend () -> Unit): ThreadWriteFailure? {
    if (!connected()) return ThreadWriteFailure(target, ThreadWriteOutcome.NotSent)
    return try {
        send(); null
    } catch (e: CancellationException) {
        throw e
    } catch (_: UncertainOutcomeException) {
        ThreadWriteFailure(target, ThreadWriteOutcome.Unknown)
    } catch (_: Exception) {
        ThreadWriteFailure(target, ThreadWriteOutcome.Failed)
    }
}

internal fun threadGroupCommand(write: ThreadWrite.Group, commandId: String): JsonObject = buildJsonObject {
    fun group(value: ThreadGroup?): JsonElement = if (value == null) JsonNull else buildJsonObject {
        put("id", value.id); put("name", value.name); value.icon?.let { put("icon", it) }
    }
    put("type", "thread.group.set"); put("commandId", commandId); put("threadId", write.target.threadId)
    put("group", group(write.group)); put("expectedGroup", group(write.expected))
}

/** Every unarchived member of [groupId], including ones the list is filtering out. */
fun threadGroupMembers(threads: List<ThreadSummary>, groupId: String): List<ThreadSummary> =
    threads.filter { it.group?.id == groupId && !it.archived && it.archivedAt == null && it.deletedAt == null }

/** Moves [threads] into [group]; threads already there are left alone. */
fun joinThreadGroupWrites(environmentId: String, threads: List<ThreadSummary>, group: ThreadGroup): List<ThreadWrite> =
    threads.filter { it.group?.id != group.id }.map { ThreadWrite.Group(ThreadTarget(environmentId, it.id), group, it.group) }

/** Removes the grouped threads among [threads] from their groups; a group with no members is gone. */
fun leaveThreadGroupWrites(environmentId: String, threads: List<ThreadSummary>): List<ThreadWrite> =
    threads.filter { it.group != null }.map { ThreadWrite.Group(ThreadTarget(environmentId, it.id), null, it.group) }

/** Renames [groupId] on each member, keeping each member's icon. */
fun renameThreadGroupWrites(environmentId: String, threads: List<ThreadSummary>, groupId: String, name: String): List<ThreadWrite> =
    threadGroupMembers(threads, groupId).mapNotNull { thread ->
        val current = thread.group!!
        if (current.name == name) null else ThreadWrite.Group(ThreadTarget(environmentId, thread.id), current.copy(name = name), current)
    }

/** Pins [members] above the existing pins, keeping their order: keys are handed out from the last to the first. */
fun pinThreadWrites(environmentId: String, members: List<ThreadSummary>, threads: List<ThreadSummary>): List<ThreadWrite> {
    var first = threads.filter { it.pinnedAt != null }.mapNotNull { it.pinOrderKey }.minOrNull()
    return members.asReversed().map { thread ->
        val key = pinOrderKeyBefore(first)
        if (key != null) first = key
        ThreadWrite.Action(ThreadTarget(environmentId, thread.id), ThreadAction.Pin, key)
    }.asReversed()
}

/** The group [name] stands for: a listed one with that name (any case), else a new one with [newId]. */
fun threadGroupNamed(listed: List<ThreadGroup>, name: String, newId: String): ThreadGroup =
    listed.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: ThreadGroup(newId, name)
