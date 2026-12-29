/* Thread handoff rules adapted from T3 Code client-runtime `state/peerLinks.ts`, `state/threadShell.ts`,
 * `handoffRequest.ts` and contracts `orchestratorMcp.ts` (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.core.model

import kotlinx.serialization.Serializable

/** T3 `OrchestrationV2ThreadHandoff.state`. */
@Serializable
enum class HandoffState { Pending, Departing, Departed, Failed }

/**
 * A thread moving to a linked environment (T3 thread/shell `handoff`). `Pending` waits for the thread's turn to end;
 * `Departing` takes no new runs; `Departed` continues on [environmentId] as [threadId] and only reads here; `Failed`
 * carries [lastError]. [Serializable] for the encrypted shell cache only; new fields need defaults.
 */
@Serializable
data class ThreadHandoff(
    val state: HandoffState,
    val handoffId: String,
    /** The environment the thread moves to (the server's environment id, which is also [SavedEnvironment.id]). */
    val environmentId: String,
    /** That environment's name as the thread's server knows it. */
    val label: String,
    val projectId: String? = null,
    /** `Departed` only: the thread it continues as there. */
    val threadId: String? = null,
    /** `Failed` only. */
    val lastError: String? = null,
)

/** T3 `threadHandoffClosesComposer`: the copy left behind takes no messages once the move is under way. */
val ThreadHandoff?.closesComposer: Boolean get() = this?.state == HandoffState.Departing || this?.state == HandoffState.Departed

/** The server refused a move, an answer or an options read and said why: [message] is T3 `ThreadHandoffError.message`. */
class ThreadHandoffRefused(message: String) : IllegalStateException(message)

/** T3 `threadCanStartHandoff`: a thread can start a move unless one is waiting, under way or done. */
val ThreadHandoff?.canStartHandoff: Boolean get() = this == null || state == HandoffState.Failed

/**
 * The selected thread's move: its projection's `thread.handoff` when the thread has been read, else its shell row's.
 */
val ClientState.selectedHandoff: ThreadHandoff? get() =
    selectedThreadHandoff ?: threads.firstOrNull { it.id == selectedThreadId }?.handoff

/**
 * T3 `movedThreadCopyKeys`: ids of the copies moved threads left behind in [environmentId]'s [threads] whose continuation
 * this client also lists. The two are one conversation, so lists show only where it continues; a copy whose continuation
 * is not listed stays, and opening it follows the move. A listed thread also names its own source ([ThreadSummary.movedFrom]),
 * which hides that copy even when its server never recorded the move as done. [otherListed] holds threads listed for other
 * environments, and [otherSources] the `movedFrom` of those threads. Callers pass neither yet, because none holds another
 * machine's rows, so only moves within one machine are covered.
 */
fun movedThreadCopyIds(
    threads: List<ThreadSummary>, environmentId: String?, otherListed: Set<ThreadTarget> = emptySet(), otherSources: Set<ThreadTarget> = emptySet(),
): Set<String> {
    val departed = threads.mapNotNull { thread ->
        val handoff = thread.handoff?.takeIf { it.state == HandoffState.Departed } ?: return@mapNotNull null
        val continuesAs = handoff.threadId ?: return@mapNotNull null
        thread.id to ThreadTarget(handoff.environmentId, continuesAs)
    }
    if (departed.isEmpty() && otherSources.isEmpty() && threads.none { it.movedFrom != null }) return emptySet()
    // Only rows a list shows count as listed: an archived or deleted continuation must not hide the copy.
    val listed = threads.filter { it.deletedAt == null && !it.archived && it.archivedAt == null }
    val here = listed.mapTo(HashSet()) { it.id }
    val copies = departed.filter { (_, target) ->
        target in otherListed || (target.environmentId == environmentId && target.threadId in here)
    }.mapTo(HashSet()) { it.first }
    listed.forEach { thread -> thread.movedFrom?.takeIf { it.environmentId == environmentId && it.threadId != thread.id }?.let { copies += it.threadId } }
    otherSources.forEach { if (it.environmentId == environmentId) copies += it.threadId }
    return copies
}

private val THREAD_MOVE_MESSAGE_ID = Regex("^thread:import:[0-9a-f]+:continue$")

/** T3 `isThreadMoveMessage`: the message that opens a thread moved here from a linked environment. */
fun isThreadMoveMessage(messageId: String, linkedSender: Boolean): Boolean = linkedSender && THREAD_MOVE_MESSAGE_ID.matches(messageId)

/** T3 `OrchestrationV2HandoffRequestStatus`. */
enum class HandoffRequestStatus { Pending, Accepted, Declined, Cancelled }

/**
 * An agent asked the user to move its thread to a linked environment (T3 turn item `handoff_request`). The user picks
 * the machine; [environmentId] is only the agent's suggestion and [projectId] holds only for it. [inherited]: the item
 * reached this thread from a fork (projected visibility other than `local`), so only the thread that asked can answer.
 */
data class HandoffRequest(
    val itemId: String,
    val threadId: String,
    val status: HandoffRequestStatus,
    val environmentId: String? = null,
    val label: String? = null,
    val projectId: String? = null,
    val acceptedEnvironmentId: String? = null,
    val acceptedLabel: String? = null,
    /** The move that accepting started; with [failure], so a failed move reaches this card. */
    val acceptedHandoffId: String? = null,
    /** Why the accepted move failed. [status] stays Accepted, the user's answer. */
    val failure: String? = null,
    val inherited: Boolean = false,
)

/** T3 `handoffRequestDisplay`. */
sealed interface HandoffRequestDisplay {
    data object Pending : HandoffRequestDisplay
    /** Inherited by a fork: only the thread that asked can move. */
    data class PendingElsewhere(val label: String) : HandoffRequestDisplay
    data class Answered(val accepted: Boolean, val label: String) : HandoffRequestDisplay
}

fun HandoffRequest.display(): HandoffRequestDisplay = when (status) {
    HandoffRequestStatus.Pending -> if (inherited) HandoffRequestDisplay.PendingElsewhere("Waiting in the original thread") else HandoffRequestDisplay.Pending
    HandoffRequestStatus.Accepted -> if (failure != null) HandoffRequestDisplay.Answered(false, "Move failed: $failure") else HandoffRequestDisplay.Answered(true, acceptedLabel?.let { "Accepted for $it" } ?: "Accepted")
    HandoffRequestStatus.Declined -> HandoffRequestDisplay.Answered(false, "Declined")
    HandoffRequestStatus.Cancelled -> HandoffRequestDisplay.Answered(false, "Closed")
}

/** T3 `ThreadHandoffProjectChoice`: a project on the target machine the thread can land in. */
data class HandoffProjectChoice(val id: String, val title: String, val workspaceRoot: String)

/**
 * One machine a thread can move to (T3 `ThreadHandoffOption`). A non-null [reason] says why it cannot take the thread,
 * unless [projectSelectionRequired], where the user picks one of [projectChoices] there instead.
 */
data class ThreadHandoffOption(
    val environmentId: String,
    val label: String,
    val projectId: String? = null,
    val reason: String? = null,
    val projectSelectionRequired: Boolean = false,
    val projectChoices: List<HandoffProjectChoice> = emptyList(),
) {
    /** The machine can take the thread, possibly after a project pick. */
    val movable: Boolean get() = reason == null || projectSelectionRequired
}

/**
 * T3 `defaultHandoffTarget`: the machine a move starts on before the user picks: [preferred] while it can take the
 * thread, else the only one that can. Several with no preference leave the choice blank.
 */
fun defaultHandoffTarget(options: List<ThreadHandoffOption>, preferred: String?): ThreadHandoffOption? {
    val movable = options.filter { it.movable }
    return movable.firstOrNull { it.environmentId == preferred } ?: movable.singleOrNull()
}

/** T3 `handoffRequestTarget`: the user's pick, else the agent's suggestion, while it can take the thread. */
fun handoffRequestTarget(options: List<ThreadHandoffOption>, wanted: String?): ThreadHandoffOption? =
    options.firstOrNull { it.environmentId == wanted && it.movable }

/**
 * The project a move to [option] should name: [picked] when the machine requires a pick and it is one of its choices; the
 * agent's [suggestedProjectId] when [option] is the machine it suggested; otherwise none (the server finds the project).
 * Null [HandoffProjectResolution.ready] means a pick is still required.
 */
data class HandoffProjectResolution(val projectId: String?, val ready: Boolean)

fun handoffProject(option: ThreadHandoffOption, picked: String?, suggestedEnvironmentId: String? = null, suggestedProjectId: String? = null): HandoffProjectResolution {
    val suggested = suggestedProjectId?.takeIf { option.environmentId == suggestedEnvironmentId }
    if (suggested != null) return HandoffProjectResolution(suggested, true)
    if (!option.projectSelectionRequired) return HandoffProjectResolution(null, option.reason == null)
    val choice = option.projectChoices.firstOrNull { it.id == picked }
    return HandoffProjectResolution(choice?.id, choice != null)
}
