/* Pending background work adapted from T3 Code contracts (OrchestrationV2PendingBackgroundTask) and
 * shared/orchestrationV2PendingBackgroundWork.ts (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.core.model

/**
 * Work the provider still runs after the latest run ended (T3 `PendingBackgroundWorkTask`).
 * [kind] is `subagent`, `command`, `monitor` or `background_task`; absent and unknown kinds decode as `background_task`.
 */
data class PendingBackgroundTask(
    val taskId: String,
    val kind: String = BACKGROUND_TASK_KIND,
    val description: String? = null,
    /** Subagents only: the local child thread doing the work. */
    val childThreadId: String? = null,
    /** The agent declared it resumes when this work ends. */
    val awaited: Boolean = false,
    /** Awaited work that ends only after a person acts outside the thread (T3 `needsUserAction`). */
    val needsUserAction: Boolean = false,
    /** When [needsUserAction] was last turned on (T3 `needsUserActionAt`, ISO timestamp). */
    val needsUserActionAt: String? = null,
)

const val BACKGROUND_TASK_KIND = "background_task"
private val BACKGROUND_WORK_KINDS = setOf("subagent", "command", "monitor", BACKGROUND_TASK_KIND)

/** T3's contract decodes absent and unknown kinds as `background_task`. */
fun backgroundWorkKind(kind: String?): String = kind?.takeIf { it in BACKGROUND_WORK_KINDS } ?: BACKGROUND_TASK_KIND

/**
 * T3 `backgroundWorkHoldsCompletion`: commands and monitors are as often a dev server or its watchdog as a wait,
 * so they hold only when the agent marks them awaited.
 */
fun backgroundWorkHoldsCompletion(tasks: List<PendingBackgroundTask>): Boolean =
    tasks.any { it.awaited || (it.kind != "command" && it.kind != "monitor") }

/** T3 `backgroundWorkNeedsUserAction`: the agent waits on work only a person can finish, so the thread asks for input. */
fun backgroundWorkNeedsUserAction(tasks: List<PendingBackgroundTask>): Boolean =
    tasks.any { it.needsUserAction && it.taskId.isNotBlank() }

/**
 * T3 `subagentUserWait` background-task selection: among tasks with [PendingBackgroundTask.needsUserAction], the newest
 * [PendingBackgroundTask.needsUserActionAt] wins (undated marks lose to dated ones, ties by largest
 * [PendingBackgroundTask.taskId]). Returns `background:<taskId>@<at>` or `background:<taskId>` when undated.
 */
fun backgroundWorkUserWaitId(tasks: List<PendingBackgroundTask>): String? {
    var bestTaskId: String? = null
    var bestAt: String? = null
    for (task in tasks) {
        if (!task.needsUserAction || task.taskId.isBlank()) continue
        val at = task.needsUserActionAt?.takeIf { it.isNotBlank() }
        val cmp = compareUserActionTimes(at, bestAt)
        if (bestTaskId == null || cmp > 0 || (cmp == 0 && task.taskId > bestTaskId)) {
            bestTaskId = task.taskId
            bestAt = at
        }
    }
    val winner = bestTaskId ?: return null
    return if (bestAt == null) "background:$winner" else "background:$winner@$bestAt"
}

/** Newest [PendingBackgroundTask.needsUserActionAt] among tasks with [PendingBackgroundTask.needsUserAction], or null. */
fun backgroundWorkUserActionAt(tasks: List<PendingBackgroundTask>): String? {
    var bestAt: String? = null
    for (task in tasks) {
        if (!task.needsUserAction || task.taskId.isBlank()) continue
        val at = task.needsUserActionAt?.takeIf { it.isNotBlank() } ?: continue
        if (bestAt == null || compareUserActionTimes(at, bestAt) > 0) bestAt = at
    }
    return bestAt
}

private fun compareUserActionTimes(a: String?, b: String?): Int {
    val aMs = a?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() }
    val bMs = b?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() }
    return when {
        aMs != null && bMs != null -> aMs.compareTo(bMs)
        aMs != null -> 1
        bMs != null -> -1
        a == null && b == null -> 0
        a == null -> -1
        b == null -> 1
        else -> a.compareTo(b)
    }
}
