/* Move derivation adapted from T3 Code (MIT): packages/client-runtime/src/state/threadWorkflows.ts (queuedRunMoves).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.core.model

/**
 * Where one queued message can move. [beforeRunId] is the `queued-run.reorder` argument: the run to insert before,
 * or [Append] to go last. A null [QueuedMove] means the move is not possible (already first or last).
 */
data class QueuedMoves(val up: QueuedMove?, val down: QueuedMove?) {
    companion object { val None = QueuedMoves(null, null) }
}

/** [beforeRunId] null appends the run at the end of the queue (the wire's `beforeRunId: null`). */
data class QueuedMove(val beforeRunId: String?)

/**
 * T3 `queuedRunMoves`: a move inserts before the destination's successor, so moving up targets the previous row and
 * moving down targets the row after the next one, or null to append. A queue of fewer than two rows cannot move.
 */
fun queuedRunMoves(queued: List<QueuedMessage>, index: Int): QueuedMoves {
    if (queued.size < 2 || index !in queued.indices) return QueuedMoves.None
    val up = queued.getOrNull(index - 1)?.let { QueuedMove(it.runId) }
    val down = if (queued.getOrNull(index + 1) != null) QueuedMove(queued.getOrNull(index + 2)?.runId) else null
    return QueuedMoves(up, down)
}
