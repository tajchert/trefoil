/* Resume and fork availability adapted from T3 Code (MIT): packages/client-runtime/src/state/threadExecution.ts (`canResumeThread`);
 * `/fork` command text and copy adapted from T3 Code (MIT): packages/shared/src/composerTrigger.ts (`isForkComposerCommand`)
 * and packages/client-runtime/src/state/composerDispatch.ts (`FORK_UNAVAILABLE`).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.core.model

/**
 * The selected thread's stopped or failed run [runId], which the user can continue. [blocked]: a request is pending, and T3
 * refuses the continuation until it is answered (a held queue is not released in its place either).
 */
data class RunResume(val runId: String, val blocked: Boolean = false)

/**
 * The run [runId] of [threadId] whose worktree setup failed or was stopped before the turn started, so T3 can prepare it again.
 * [stoppedAt] is when that happened: every attempt has its own, so it names the one this retries.
 */
data class SetupRetry(val threadId: String, val runId: String, val stoppedAt: String)

/** The server refused to continue a run or to retry its setup; nothing changed and [message] is its reason. */
class RunCommandRefused(message: String) : IllegalStateException(message)

/**
 * Where a fork of the selected thread starts: the run of its last completed assistant reply, shown as [messageId].
 * [sourceThreadId] is the thread that ran it, which differs from the selected one for a reply inherited from a fork's source.
 */
data class ThreadForkPoint(val sourceThreadId: String, val runId: String, val messageId: String)

/** T3 `canResumeThread` for an idle thread: a stopped run without a pending request, or a held queue with no run to continue. */
val ClientState.canResumeThread: Boolean get() = !busy && !threadBusy && (runResume?.let { !it.blocked } ?: queueHeld)

/**
 * Whether work on the selected thread rules out a fork at [point]. Its own run may be waiting (for a subagent or background
 * work): the reply is complete, and T3 forks from it.
 */
fun ClientState.workBlocksFork(point: ThreadForkPoint): Boolean {
    if (!threadBusy) return false
    val waiting = runs.any { it.id == point.runId && it.status == "waiting" } && (activeRunId == null || activeRunId == point.runId)
    return !waiting || copy(activeRunId = null, runs = runs.filterNot { it.id == point.runId }).threadBusy
}

const val FORK_UNAVAILABLE = "Cannot fork from the last response."

/** `/fork` as the whole message. */
fun isForkCommand(text: String): Boolean = text.trim().equals("/fork", ignoreCase = true)
