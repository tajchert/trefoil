package com.tajchert.trefoil.core.model

/**
 * Agent awareness: which threads deserve a notification, derived from shell rows only. Ported from T3 Code
 * `packages/shared/src/agentAwareness.ts` and the alert rules of its relay (MIT, see `protocol/T3-LICENSE.txt`).
 * Everything here is pure; thread titles are conversation content and are never logged.
 */

enum class AwarenessPhase { Starting, Running, WaitingForApproval, WaitingForInput, Completed, Failed }

enum class AgentAlertKind { Approval, Input, Finished, Failed }

/** One thing to tell the user about [threadId]; [threadTitle] may be blank. */
data class AgentAlert(
    val environmentId: String, val threadId: String, val kind: AgentAlertKind,
    val threadTitle: String, val projectId: String,
)

/**
 * What a thread waits on: an approval or input [kind] and the deciding request (the thread's own, or its newest waiting
 * subagent's). A null [requestId] matches any request of the same kind.
 */
data class AgentAttention(val kind: AgentAlertKind, val requestId: String?) {
    fun sameAs(other: AgentAttention?) =
        other != null && kind == other.kind && (requestId == null || other.requestId == null || requestId == other.requestId)
}

/** Edge-trigger memory between observations. Opaque to callers; start from `AgentAlertTrack()`. */
data class AgentAlertTrack(
    val environmentId: String? = null,
    /** Null until a fresh snapshot was adopted, so nothing fires at first load, reconnect or environment switch. */
    val phases: Map<String, AwarenessPhase>? = null,
    /** Top-level threads seen working (or waiting during a run) since the baseline; only these may alert as finished or failed. */
    val worked: Set<String> = emptySet(),
    /** Completions waiting out the confirm delay: thread id to the time they were first seen, epoch millis. */
    val pendingCompletions: Map<String, Long> = emptyMap(),
    /** Threads with an alert that was returned and not cleared yet, by kind. */
    val alerted: Map<String, AgentAlertKind> = emptyMap(),
    /** Which completion each [pendingCompletions] entry is (`latestRunId` and `latestRunCompletedAt`). */
    val pendingCompletionRuns: Map<String, String> = emptyMap(),
    /** The attention of every thread observed waiting at the last observation. */
    val attention: Map<String, AgentAttention> = emptyMap(),
    /** The attention behind each approval or input entry of [alerted]. */
    val alertedAttention: Map<String, AgentAttention> = emptyMap(),
    /** Which run (`latestRunId` and `latestRunCompletedAt`) each finished or failed entry of [alerted] is about. */
    val alertedRuns: Map<String, String> = emptyMap(),
    /**
     * Per top-level thread, the still-pending request ids (its own and its subagents') that already alerted, whichever of them
     * decides the phase now; ids no longer pending are dropped at every observation.
     */
    val alertedRequests: Map<String, Set<String>> = emptyMap(),
    /** The run of every listed thread at the last observation since the baseline, to spot runs that started and ended in between. */
    val runs: Map<String, AgentRun> = emptyMap(),
    /**
     * The run whose blocked tool calls alerted, per thread, kept after the alert is cleared: once seen, work held behind that
     * run reads as running again, and its end must not alert the same run a second time.
     */
    val deniedRuns: Map<String, String> = emptyMap(),
)

/** A thread's latest run as the shell reports it: `latestRunId` and `latestRunCompletedAt`. */
data class AgentRun(val runId: String?, val completedAt: String?)

/**
 * Result of one observation. Post [alerts], cancel the notifications of the thread ids in [clear], and observe
 * again at [recheckAtMillis] (epoch millis) even if the state does not change.
 */
data class AgentAlertStep(
    val track: AgentAlertTrack, val alerts: List<AgentAlert> = emptyList(),
    val clear: Set<String> = emptySet(), val recheckAtMillis: Long? = null,
)

/** How long a completion must hold before it alerts; a run can end just before its continuation starts. */
const val AGENT_COMPLETION_CONFIRM_MS = 5_000L

/** T3 relay `TERMINAL_NOTIFICATION_FRESHNESS_MS`: an older finish or failure is history, not news. */
private const val TERMINAL_FRESHNESS_MS = 2 * 60 * 1_000L

/** Stale rows hold a due completion back; tick again after this instead of immediately. */
private const val STALE_RECHECK_MS = 1_000L

/**
 * The awareness phase of top-level [thread] given all shell rows in [threads], or null when there is nothing to show.
 * T3 `projectThreadAwarenessV2` plus the relay's archive filter, newest waiting subagent and `snoozedCompletion`.
 * [now] is unused: T3 judges a snooze at the completion time, not the observation time.
 */
@Suppress("UNUSED_PARAMETER")
fun threadAwareness(thread: ThreadSummary, threads: List<ThreadSummary>, now: Long): AwarenessPhase? =
    awarenessOf(thread, waitingChildren(threads)[thread.id]?.kind)

/**
 * One observation of the client state. [connected] is a live connection and [fresh] means the shell snapshot is
 * current, not the cache kept across a reconnect. Rules follow T3's relay alerts:
 * - a move into attention, or to another request or kind while waiting, alerts;
 * - a terminal phase alerts only for a thread seen working since the baseline, or whose latest run changed since the
 *   previous observation (a new run id or a newer completion time: a run that started and ended between two shell
 *   updates), and only while its completion time is at most two minutes old, a completion only once the same completion held for [AGENT_COMPLETION_CONFIRM_MS]
 *   (settling it inside that window does not cancel it, but that alert is one-shot: it is not remembered, so no later
 *   step clears it, because a settled thread has no phase that could show it no longer applies);
 * - a request that already alerted and is still pending does not alert again when it decides the phase once more (a
 *   newer subagent request was answered) and the posted alert has the same kind;
 * - a run that alerted for its blocked tool calls does not alert as finished later, when the work held behind it ends;
 * - a finished or failed alert applies only to the run it was about: a different run's completion clears it;
 * - a captain is woken by every report of its threads, so its finished alert, posted or still held, also stays while a later
 *   run is going or ended quiet, until the user opens the thread or writes to it, or it is settled or no longer a captain;
 * - a thread whose earlier alert no longer applies is in `clear`, also when it gets a new alert in the same step, so
 *   cancelling `clear` before posting `alerts` never leaves a stale notification;
 * - a connection loss forgets the baseline but keeps posted alerts until the next fresh snapshot shows whether they
 *   still apply; only an environment change clears them unseen.
 */
fun agentAlertStep(
    track: AgentAlertTrack, environmentId: String?, connected: Boolean, fresh: Boolean,
    threads: List<ThreadSummary>, now: Long,
): AgentAlertStep {
    if (environmentId == null || environmentId != track.environmentId) {
        val reset = AgentAlertTrack(environmentId)
        val clear = track.alerted.keys
        // A switch straight into a live, fresh snapshot adopts it now; the next change may be the one that alerts.
        if (environmentId == null || !connected || !fresh) return AgentAlertStep(reset, clear = clear)
        return AgentAlertStep(adopt(reset, threads).first, clear = clear)
    }
    if (!connected) {
        val kept = AgentAlertTrack(
            environmentId, alerted = track.alerted, alertedAttention = track.alertedAttention, alertedRuns = track.alertedRuns,
            alertedRequests = track.alertedRequests, deniedRuns = track.deniedRuns,
        )
        return AgentAlertStep(kept)
    }
    val previous = track.phases
    if (previous == null) {
        if (!fresh) return AgentAlertStep(track)
        val (adopted, clear) = adopt(track, threads)
        return AgentAlertStep(adopted, clear = clear)
    }
    if (!fresh) {
        val due = track.pendingCompletions.values.minOrNull()?.plus(AGENT_COMPLETION_CONFIRM_MS)
        return AgentAlertStep(track, recheckAtMillis = due?.coerceAtLeast(now + STALE_RECHECK_MS))
    }

    val children = waitingChildren(threads, track.alertedRequests.values.flatten().toSet())
    val requests = pendingRequests(threads)
    val phases = LinkedHashMap<String, AwarenessPhase>()
    val worked = HashSet<String>()
    val runs = LinkedHashMap<String, AgentRun>()
    val alertedRuns = LinkedHashMap<String, String>()
    val alertedRequests = LinkedHashMap<String, Set<String>>()
    val deniedRuns = LinkedHashMap<String, String>()
    val pending = LinkedHashMap<String, Long>()
    val pendingRuns = LinkedHashMap<String, String>()
    val attention = LinkedHashMap<String, AgentAttention>()
    val alerted = LinkedHashMap<String, AgentAlertKind>()
    val alertedAttention = LinkedHashMap<String, AgentAttention>()
    val alerts = ArrayList<AgentAlert>()
    val clear = LinkedHashSet<String>()
    for (row in threads.distinctBy { it.id }) {
        val id = row.id
        val child = children[id]
        val phase = alertPhaseOf(row, child?.kind)
        if (phase != null) phases[id] = phase
        val asking = attentionOf(row, child, phase)
        // A side chat's own waits reach the user through its parent; its result is all it announces.
        val waiting = asking?.takeUnless { row.sideChat }
        if (waiting != null) attention[id] = waiting
        val run = AgentRun(row.latestRunId, row.latestRunCompletedAt)
        runs[id] = run
        track.deniedRuns[id]?.takeIf { it == runIdentity(row) }?.let { deniedRuns[id] = it }
        // A run that started and ended between two observations never showed a working phase; it counts for its terminal phase only.
        val advanced = runAdvanced(track.runs[id], run)
        var working = id in track.worked || countsAsWork(row, phase, asking) ||
            (advanced && (phase == AwarenessPhase.Completed || phase == AwarenessPhase.Failed))
        var kind: AgentAlertKind? = null
        /** The deciding request already alerted and the posted alert has its kind: keep that alert, retargeted, without a new one. */
        var keepFor: AgentAttention? = null
        /** Settled during its confirm window: alerted once and never tracked, since nothing later could clear it. */
        var oneShot = false
        /** The run a finished alert is about when it is not the latest one: a captain was woken inside the confirm window. */
        var earlierRun: String? = null

        /** A held completion: alert once it is due (if still fresh), else keep waiting. */
        fun holdCompletion(firstSeen: Long, run: String) {
            if (now >= firstSeen + AGENT_COMPLETION_CONFIRM_MS) {
                working = false
                // A run that ended on blocked tool calls alerts like a finished one, but asks for the user.
                if (terminalIsFresh(row.latestRunCompletedAt, now)) kind = if (row.hasUnseenPermissionDenial()) AgentAlertKind.Input else AgentAlertKind.Finished
                if (kind == AgentAlertKind.Input) deniedRuns[id] = run
            } else { pending[id] = firstSeen; pendingRuns[id] = run }
        }

        val prior = track.pendingCompletions[id]
        val priorRun = track.pendingCompletionRuns[id]
        val sameRun = prior != null && priorRun == runIdentity(row)
        val carried = prior != null && !sameRun && priorRun != null &&
            phase != AwarenessPhase.Completed && phase != AwarenessPhase.Failed && row.keepsCaptainResult(priorRun, phase)
        when {
            waiting != null -> if (!waiting.sameAs(track.attention[id])) {
                val alreadyAlerted = waiting.requestId != null && waiting.requestId in track.alertedRequests[id].orEmpty()
                if (alreadyAlerted && track.alerted[id] == waiting.kind) keepFor = waiting else kind = waiting.kind
            }
            // The captain's result still waits out its window; the run going on meanwhile stays tracked.
            carried -> if (now >= prior!! + AGENT_COMPLETION_CONFIRM_MS) {
                if (terminalIsFresh(completedAtOf(priorRun!!), now)) { kind = AgentAlertKind.Finished; earlierRun = priorRun }
            } else { pending[id] = prior; pendingRuns[id] = priorRun!! }
            // T3 alerts terminal moves from a non-terminal phase only (or a new run that failed meanwhile); Completed -> Failed
            // reaches here only while that completion is still unconfirmed, because a confirmed one already took the thread out of `worked`.
            phase == AwarenessPhase.Failed -> if ((previous[id] != AwarenessPhase.Failed || advanced) && working) {
                working = false
                if (terminalIsFresh(row.latestRunCompletedAt, now)) kind = AgentAlertKind.Failed
            }
            phase == AwarenessPhase.Completed && id in deniedRuns -> working = false
            phase == AwarenessPhase.Completed -> if (working) {
                val firstSeen = when {
                    sameRun -> prior
                    prior != null || previous[id] != AwarenessPhase.Completed || advanced -> now
                    else -> null
                }
                if (firstSeen != null) holdCompletion(firstSeen, runIdentity(row))
            }
            // Relay: a held completion settled during its hold still alerts; only settlement may hide it.
            phase == null && sameRun && working && row.settledOverride == "settled" &&
                alertPhaseOf(row.copy(settledOverride = null), child?.kind) == AwarenessPhase.Completed -> {
                holdCompletion(prior!!, runIdentity(row))
                oneShot = true
            }
        }
        if (working) worked += id
        val old = track.alerted[id]
        val stillPending = requests[id].orEmpty()
        track.alertedRequests[id]?.intersect(stillPending)?.takeIf { it.isNotEmpty() }?.let { alertedRequests[id] = it }
        if (kind != null) {
            alerts += AgentAlert(environmentId, id, kind!!, row.title, row.projectId)
            if (!oneShot) alerted[id] = kind!!
            if (waiting != null) {
                alertedAttention[id] = waiting
                waiting.requestId?.let { alertedRequests[id] = alertedRequests[id].orEmpty() + it }
            } else if (!oneShot) alertedRuns[id] = earlierRun ?: runIdentity(row)
            if (old != null) clear += id
        } else if (old != null && keepFor != null) {
            alerted[id] = old
            alertedAttention[id] = keepFor!!
        } else if (old != null) {
            if (alertStillApplies(old, track.alertedAttention[id], phase, waiting, track.alertedRuns[id], row)) {
                alerted[id] = old
                track.alertedAttention[id]?.let { alertedAttention[id] = it }
                track.alertedRuns[id]?.let { alertedRuns[id] = it }
            } else clear += id
        }
    }
    // Alerts of threads gone from the list (deleted, or dropped from the shell).
    track.alerted.keys.forEach { if (it !in alerted) clear += it }
    val recheck = pending.values.minOrNull()?.plus(AGENT_COMPLETION_CONFIRM_MS)
    val next = AgentAlertTrack(
        environmentId, phases, worked, pending, alerted, pendingRuns, attention, alertedAttention, alertedRuns, alertedRequests, runs, deniedRuns,
    )
    return AgentAlertStep(next, alerts, clear, recheck)
}

/**
 * Fresh snapshot after a (re)connect: remember phases without alerting. Threads already starting, running or waiting
 * during a run count as working. Alerts kept across a connection loss stay when they still apply, else they are cleared.
 */
private fun adopt(track: AgentAlertTrack, threads: List<ThreadSummary>): Pair<AgentAlertTrack, Set<String>> {
    val children = waitingChildren(threads, track.alertedRequests.values.flatten().toSet())
    val requests = pendingRequests(threads)
    val phases = LinkedHashMap<String, AwarenessPhase>()
    val attention = LinkedHashMap<String, AgentAttention>()
    val worked = HashSet<String>()
    val runs = LinkedHashMap<String, AgentRun>()
    val rows = HashMap<String, ThreadSummary>()
    for (row in threads.distinctBy { it.id }) {
        runs[row.id] = AgentRun(row.latestRunId, row.latestRunCompletedAt)
        rows[row.id] = row
        val child = children[row.id]
        val phase = alertPhaseOf(row, child?.kind) ?: continue
        phases[row.id] = phase
        val asking = attentionOf(row, child, phase)
        if (asking != null && !row.sideChat) attention[row.id] = asking
        if (countsAsWork(row, phase, asking)) worked += row.id
    }
    val alerted = track.alerted.filter { (id, kind) ->
        alertStillApplies(kind, track.alertedAttention[id], phases[id], attention[id], track.alertedRuns[id], rows[id])
    }
    val alertedRequests = track.alertedRequests.mapNotNull { (id, ids) ->
        ids.intersect(requests[id].orEmpty()).takeIf { it.isNotEmpty() }?.let { id to it }
    }.toMap()
    val adopted = track.copy(
        phases = phases, worked = worked, pendingCompletions = emptyMap(), pendingCompletionRuns = emptyMap(),
        attention = attention, alerted = alerted, alertedAttention = track.alertedAttention.filterKeys { it in alerted },
        alertedRuns = track.alertedRuns.filterKeys { it in alerted }, alertedRequests = alertedRequests, runs = runs,
        deniedRuns = track.deniedRuns.filter { (id, run) -> rows[id]?.let(::runIdentity) == run },
    )
    return adopted to (track.alerted.keys - alerted.keys)
}

/** Starting or running, or waiting on the user while a run is active (T3 alerts terminal moves from any live phase). */
private fun countsAsWork(row: ThreadSummary, phase: AwarenessPhase?, waiting: AgentAttention?) =
    phase == AwarenessPhase.Starting || phase == AwarenessPhase.Running ||
        (waiting != null && (row.activityRunStatus != null || row.activeRunId != null || row.hasOwnRequest() || row.backgroundWorkNeedsUserAction || row.completionHeldBackgroundWork))

private fun ThreadSummary.hasOwnRequest() = pendingRequestKind != null && pendingRequestKind != "auth_refresh"

private fun attentionOf(row: ThreadSummary, child: WaitingChild?, phase: AwarenessPhase?): AgentAttention? {
    val kind = when (phase) {
        AwarenessPhase.WaitingForApproval -> AgentAlertKind.Approval
        AwarenessPhase.WaitingForInput -> AgentAlertKind.Input
        else -> return null
    }
    val requestId = when {
        row.hasOwnRequest() -> row.pendingRequestId
        row.backgroundWorkNeedsUserAction -> row.backgroundWorkUserWaitId
        else -> child?.requestId
    }
    return AgentAttention(kind, requestId)
}

/**
 * A finished or failed alert applies only to the run in [alertedRun] (unknown: any run); [row] is the thread now, if listed.
 * An input alert with a run instead of a request is about that run's blocked tool calls, until the user opens the thread.
 */
private fun alertStillApplies(
    kind: AgentAlertKind, alertedFor: AgentAttention?, phase: AwarenessPhase?, waiting: AgentAttention?, alertedRun: String?,
    row: ThreadSummary?,
) = when (kind) {
    AgentAlertKind.Approval, AgentAlertKind.Input -> if (alertedFor == null && alertedRun != null) {
        phase == AwarenessPhase.Completed && sameRunAs(alertedRun, row) && row?.hasUnseenPermissionDenial() == true
    } else waiting != null && (alertedFor ?: AgentAttention(kind, null)).sameAs(waiting)
    AgentAlertKind.Finished -> if (row?.captain != null && alertedRun != null) row.keepsCaptainResult(alertedRun, phase)
        else phase == AwarenessPhase.Completed && sameRunAs(alertedRun, row)
    AgentAlertKind.Failed -> phase == AwarenessPhase.Failed && sameRunAs(alertedRun, row)
}

private fun sameRunAs(alertedRun: String?, row: ThreadSummary?) = alertedRun == null || (row != null && runIdentity(row) == alertedRun)

private fun runIdentity(row: ThreadSummary) = "${row.latestRunId}\n${row.latestRunCompletedAt}"

private fun completedAtOf(runIdentity: String) = runIdentity.substringAfter('\n')

/**
 * Whether the finished result of [run] is still news on a captain now in [phase]: the run is the latest one, or a later run
 * is queued, going or ended quiet (a report woke the captain), and the user has neither opened the thread nor written to it.
 */
private fun ThreadSummary.keepsCaptainResult(run: String, phase: AwarenessPhase?): Boolean {
    if (captain == null || archivedAt != null || archived || deletedAt != null || settledOverride == "settled") return false
    val ended = epochMillis(completedAtOf(run))
    if (ended != null) {
        if (epochMillis(lastVisitedAt)?.let { it >= ended } == true) return false
        if (epochMillis(latestUserAuthoredMessageAt)?.let { it > ended } == true) return false
    }
    val runStatus = activityRunStatus ?: status
    return when (phase) {
        AwarenessPhase.Completed -> runIdentity(this) == run
        AwarenessPhase.Starting, AwarenessPhase.Running -> true
        null -> runStatus == "queued" || (runStatus == "completed" && latestRunQuiet)
        else -> false
    }
}

/** The latest run changed since [before]: another run id, or a completion time newer than the one recorded (or newly set). */
private fun runAdvanced(before: AgentRun?, now: AgentRun): Boolean {
    if (before == null) return false
    if (now.runId != null && now.runId != before.runId) return true
    val completedAt = epochMillis(now.completedAt) ?: return false
    val earlier = epochMillis(before.completedAt) ?: return true
    return completedAt > earlier
}

/** Relay `isFreshTerminalNotification`; an unreadable completion time counts as fresh, so the alert is not lost. */
private fun terminalIsFresh(latestRunCompletedAt: String?, now: Long): Boolean {
    val completedAt = epochMillis(latestRunCompletedAt) ?: return true
    return now - completedAt <= TERMINAL_FRESHNESS_MS
}

private fun ThreadSummary.isListedLineage() = relationshipToParent != "subagent" && !sideChat && !workflowStep

/** What a T3 subagent or side chat waits on the user for, keyed so each wait alerts once. */
private data class SubagentUserWait(val id: String?, val waitsForInput: Boolean)

/**
 * T3 `subagentUserWait`, plus the relay's archive/delete check. A wait only the user can end (`needsUserAction`)
 * has no card and outlives the run, so it skips the live-run gate; it is all a side chat sends.
 */
private fun ThreadSummary.subagentUserWait(): SubagentUserWait? {
    if (archivedAt != null || archived || deletedAt != null) return null
    val subagent = relationshipToParent == "subagent" && !isProviderNativeSubagentThread()
    if (!subagent && !sideChat) return null
    val request = pendingRequestKind
    if (
        subagent &&
        request != null &&
        request != "auth_refresh" &&
        (request != "user_input" || pendingRequestUserOnly) &&
        // The activity run stays set when a follow-up is queued behind a blocked run.
        activityRunStatus != null
    ) {
        return SubagentUserWait(pendingRequestId, waitsForInput = request == "user_input")
    }
    if (backgroundWorkNeedsUserAction) {
        return SubagentUserWait(backgroundWorkUserWaitId, waitsForInput = true)
    }
    return null
}

/**
 * T3 `subagentQuestion` for a captain's thread: a question to its captain, open while the run is live or, asked without
 * waiting, after it. Answered by the captain first, so see [captainAnswerPending] and `captainMayAnswer`. [captain] is the
 * thread's direct parent.
 */
fun ThreadSummary.asksCaptain(captain: ThreadSummary?): Boolean =
    captain?.captain != null && captain.id == parentThreadId &&
        relationshipToParent == "subagent" && !isProviderNativeSubagentThread() &&
        pendingRequestKind == "user_input" && (activityRunStatus != null || pendingRequestBlocking == false)

/**
 * T3 `isAnsweringChildQuestion` for a captain, what the thread list holds a question back on: the captain is running or
 * queued, or no run of it was requested or ended since [askedAt] and it is still to be woken.
 */
fun ThreadSummary.captainAnswerPending(askedAt: String?): Boolean {
    val live = if (activityRunStatusPresent) activityRunStatus != null
        else status in setOf("preparing", "starting", "running", "waiting")
    if (live) return true
    val asked = epochMillis(askedAt) ?: return false
    fun since(value: String?) = epochMillis(value)?.let { it >= asked } == true
    return status == "queued" || !(since(latestRunRequestedAt) || since(latestRunCompletedAt))
}

/**
 * T3 `captainMayAnswer`, what alerts are held on: a captain leaves open what only the user can decide, so the end of a
 * turn after the question makes it the user's.
 */
private fun ThreadSummary.captainMayAnswer(askedAt: String?): Boolean {
    val asked = epochMillis(askedAt) ?: return false
    val completedAt = epochMillis(latestRunCompletedAt)
    return activityRunStatus != null || status == "queued" || completedAt == null || completedAt < asked
}

/**
 * A captain's thread asking its captain: the wait, and whether the captain can still answer it. A user-only question alerts
 * at once, also after the run ended: on purpose, as upstream's thread list does and its relay does not.
 */
private fun ThreadSummary.captainQuestion(byId: Map<String, ThreadSummary>): Pair<SubagentUserWait, Boolean>? {
    if (archivedAt != null || archived || deletedAt != null) return null
    val captain = byId[parentThreadId]
    if (!asksCaptain(captain)) return null
    // A card only the user can answer is never the captain's to answer.
    val withCaptain = !pendingRequestUserOnly && captain!!.captainMayAnswer(pendingRequestCreatedAt)
    return SubagentUserWait(pendingRequestId, waitsForInput = true) to withCaptain
}

private class WaitingChild(val kind: String, val requestId: String?, val updatedAt: Long)

/**
 * Top-level thread id to its newest waiting subagent (relay `currentSubagentRequestFor`). A child maps to the
 * ancestor reached by walking `parentThreadId` through subagents and side chats; a missing parent or a cycle drops
 * it. Among several, the newest `updatedAt` wins and the first listed breaks ties.
 */
private fun waitingChildren(threads: List<ThreadSummary>, alertedIds: Set<String> = emptySet()): Map<String, WaitingChild> {
    val byId = HashMap<String, ThreadSummary>()
    threads.forEach { byId.putIfAbsent(it.id, it) }
    val newest = HashMap<String, WaitingChild>()
    for (child in threads) {
        // What a captain left to the user and was told stays theirs, also while its next turn runs.
        val wait = child.subagentUserWait()
            ?: child.captainQuestion(byId)?.takeIf { (question, withCaptain) -> !withCaptain || question.id in alertedIds }?.first
            ?: continue
        val top = topLevelOf(child, byId) ?: continue
        val updated = epochMillis(child.updatedAt) ?: Long.MIN_VALUE
        val current = newest[top]
        val kind = if (wait.waitsForInput) "user_input" else "approval"
        if (current == null || updated > current.updatedAt) newest[top] = WaitingChild(kind, wait.id, updated)
    }
    return newest
}

/** Top-level thread id to every pending request id that may decide its phase: its own and those of all its waiting subagents. */
private fun pendingRequests(threads: List<ThreadSummary>): Map<String, Set<String>> {
    val byId = HashMap<String, ThreadSummary>()
    threads.forEach { byId.putIfAbsent(it.id, it) }
    val result = HashMap<String, MutableSet<String>>()
    for (row in threads) {
        // Held questions count too, so an alerted one is remembered until it is answered.
        val childWait = row.subagentUserWait() ?: row.captainQuestion(byId)?.first
        if (childWait != null) {
            val top = topLevelOf(row, byId) ?: continue
            childWait.id?.let { result.getOrPut(top) { HashSet() } += it }
            continue
        }
        if (!row.isListedLineage() || row.archivedAt != null || row.archived || row.deletedAt != null) continue
        if (row.hasOwnRequest()) row.pendingRequestId?.let { result.getOrPut(row.id) { HashSet() } += it }
        if (row.backgroundWorkNeedsUserAction) row.backgroundWorkUserWaitId?.let { result.getOrPut(row.id) { HashSet() } += it }
    }
    return result
}

private fun topLevelOf(child: ThreadSummary, byId: Map<String, ThreadSummary>): String? {
    val seen = hashSetOf(child.id)
    var current = child
    while (current.relationshipToParent == "subagent" || current.sideChat) {
        val parentId = current.parentThreadId ?: return null
        if (!seen.add(parentId)) return null
        current = byId[parentId] ?: return null
    }
    return current.id
}

/**
 * [awarenessOf] as the alerts see it: a side chat takes part too (T3 `projectThreadAwarenessV2`), so its finished or failed run is
 * told like any thread's. It stays out of [threadAwareness], and its waits never alert on their own.
 */
private fun alertPhaseOf(thread: ThreadSummary, childKind: String?) = awarenessOf(thread, childKind, includeSideChat = true)

private fun awarenessOf(thread: ThreadSummary, childKind: String?, includeSideChat: Boolean = false): AwarenessPhase? {
    val listed = thread.isListedLineage() || (includeSideChat && thread.sideChat)
    if (!listed || thread.archivedAt != null || thread.archived || thread.deletedAt != null) return null
    val runStatus = thread.activityRunStatus ?: thread.status
    val phase = when {
        thread.pendingRequestKind == "user_input" -> AwarenessPhase.WaitingForInput
        thread.pendingRequestKind != null && thread.pendingRequestKind != "auth_refresh" -> AwarenessPhase.WaitingForApproval
        thread.backgroundWorkNeedsUserAction -> AwarenessPhase.WaitingForInput
        childKind != null -> if (childKind == "user_input") AwarenessPhase.WaitingForInput else AwarenessPhase.WaitingForApproval
        else -> when (runStatus) {
            "preparing", "starting" -> AwarenessPhase.Starting
            "running", "waiting" -> AwarenessPhase.Running
            "completed" -> if (thread.parkedOnBackgroundWork || (thread.monitorHoldsWakeCompletion && !thread.hasUnseenPermissionDenial())) AwarenessPhase.Running else AwarenessPhase.Completed
            "failed" -> AwarenessPhase.Failed
            else -> null
        }
    } ?: return null
    // Like a local subagent's, a linked environment's delegated task reports its outcome through its parent (T3 49c42d9467).
    // A thread a captain there took over was the user's own, and still reports here.
    if (thread.delegatedFrom?.let { it.claimId == null } == true && (phase == AwarenessPhase.Completed || phase == AwarenessPhase.Failed)) return null
    // A stopped run, or a scheduled check that said nothing, has no result to announce.
    if (phase == AwarenessPhase.Completed && (thread.latestRunStopRequested || thread.latestRunQuiet)) return null
    if (thread.settledOverride == "settled" && !thread.parkedOnBackgroundWork &&
        (phase == AwarenessPhase.Completed || phase == AwarenessPhase.Failed || (phase == AwarenessPhase.Running && runStatus == "completed"))
    ) return null
    if (phase == AwarenessPhase.Completed && snoozedCompletion(thread)) return null
    return phase
}

/** Relay `snoozedCompletion`: the completion happened inside a snooze set before it. */
private fun snoozedCompletion(thread: ThreadSummary): Boolean {
    val completedAt = epochMillis(thread.latestRunCompletedAt) ?: return false
    val snoozedAt = epochMillis(thread.snoozedAt)
    if (snoozedAt != null && completedAt < snoozedAt) return false
    return isSnoozedAt(thread, completedAt, snoozedAt)
}

/** T3 server `isSnoozed(thread, at)`; an unreadable timestamp counts as awake, so a notification is not lost. */
private fun isSnoozedAt(thread: ThreadSummary, at: Long, snoozedAt: Long?): Boolean {
    val until = epochMillis(thread.snoozedUntil) ?: return false
    if (until <= at) return false
    if (thread.pendingGuestMessageCount > 0) return false
    if (thread.pendingRequestKind != null) {
        val created = epochMillis(thread.pendingRequestCreatedAt)
        if (thread.pendingRequestKind != "user_input" || snoozedAt == null || created == null || created > snoozedAt) return false
    }
    val completedAt = epochMillis(thread.latestRunCompletedAt)
    val wokeOnError = thread.status == "failed" && (snoozedAt == null || (completedAt != null && completedAt > snoozedAt))
    return !wokeOnError
}

private fun epochMillis(value: String?): Long? =
    value?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() }
