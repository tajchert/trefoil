/* Semantics adapted from T3 Code client-runtime (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.core.model

import java.time.Instant

private val StoppedStatuses = setOf("interrupted", "cancelled")
private val BusyStatuses = setOf("preparing", "starting", "running", "working", "streaming")

private fun instantOrNull(value: String?): Instant? = value?.let { runCatching { Instant.parse(it) }.getOrNull() }

/** When the result this row can be unread for came in: the latest run's, or the one before a quiet scheduled check. */
val ThreadSummary.resultCompletedAt: String? get() = if (latestRunQuiet) lastResultAt else latestRunCompletedAt

/**
 * T3 `hasUnseenCompletion`: the latest run finished after the server's last recorded visit. A quiet scheduled check has no
 * result of its own, but the one before it ([ThreadSummary.lastResultAt]) may be unread. A stopped run and a thread the
 * server never recorded a visit for are not unread; a visit it cannot read is.
 */
fun ThreadSummary.hasUnseenCompletion(): Boolean {
    if (status in StoppedStatuses) return false
    val completed = instantOrNull(resultCompletedAt) ?: return false
    if (lastVisitedAt.isNullOrEmpty()) return false
    val visited = instantOrNull(lastVisitedAt) ?: return true
    return completed.isAfter(visited)
}

/**
 * T3 `hasUnseenPermissionDenial`: the latest run ended on tool calls the provider blocked, and the user has not opened the
 * thread since. Unlike [hasUnseenCompletion], a missing or unreadable visit counts as unseen: the agent still needs the user.
 */
fun ThreadSummary.hasUnseenPermissionDenial(): Boolean {
    if (!latestRunPermissionDenied) return false
    val ended = instantOrNull(latestRunCompletedAt) ?: return true
    val visited = instantOrNull(lastVisitedAt) ?: return true
    return visited.isBefore(ended)
}

/**
 * T3 `shellRuntime`'s parked state: background work holds the thread's completion. A run that failed, or ended on blocked
 * tool calls nobody has seen yet, needs the user first; once the thread was opened, its running work shows again.
 */
val ThreadSummary.parkedOnBackgroundWork: Boolean get() =
    completionHeldBackgroundWork && status != "failed" && !hasUnseenPermissionDenial()

/** Whether the server records visits at all: it sends `lastVisitedAt`, null until the first one. Older servers omit it. */
val ThreadSummary.tracksVisits: Boolean get() = lastVisitedAtPresent || lastVisitedAt != null

/**
 * T3 `canMarkThreadUnread`: `thread.mark-unread` rewinds the visit to just before the latest run ended, so there has to
 * be a finished run that can read as unread, and the thread must not be working.
 */
fun ThreadSummary.canMarkUnread(): Boolean {
    if (latestRunCompletedAt == null || status in StoppedStatuses || latestRunQuiet) return false
    val runtime = activityRunStatus ?: status
    return if (runtime == "queued") activeRunId == null else runtime !in BusyStatuses
}
