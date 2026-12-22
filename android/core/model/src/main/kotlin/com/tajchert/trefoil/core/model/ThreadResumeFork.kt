/* `/fork` command text and copy adapted from T3 Code (MIT): packages/shared/src/composerTrigger.ts (`isForkComposerCommand`)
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
 * Where a fork of the selected thread starts: the run of its last completed assistant reply, shown as [messageId].
 * [sourceThreadId] is the thread that ran it, which differs from the selected one for a reply inherited from a fork's source.
 */
data class ThreadForkPoint(val sourceThreadId: String, val runId: String, val messageId: String)

const val FORK_UNAVAILABLE = "Cannot fork from the last response."

/** `/fork` as the whole message. */
fun isForkCommand(text: String): Boolean = text.trim().equals("/fork", ignoreCase = true)
