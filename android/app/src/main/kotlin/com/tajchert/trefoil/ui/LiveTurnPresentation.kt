/* Live turn layout adapted from T3 Code web MessagesTimeline.logic.ts (working and thinking rows),
 * V2LifecycleRow.tsx (SubagentTimelineLink), AgentElapsed.tsx, TimelineWorkGroupRows.logic.ts and
 * client-runtime state/subagentRuntime.ts (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.ui

import com.tajchert.trefoil.core.model.ClientState
import com.tajchert.trefoil.core.model.ModelOption
import com.tajchert.trefoil.core.model.Subagent
import com.tajchert.trefoil.core.model.ThreadCaptain
import com.tajchert.trefoil.core.model.ToolActivity

/**
 * Where the rows of an active turn go. [headerIndex] is the entry index the "Working for" header is inserted before
 * (null while idle), [orphanSubagents] are this turn's agents with no inline item in the timeline (rendered after the
 * entries), and [thinkingLabel] is the trailing live indicator (null when something else already shows liveness). Only a
 * captain's status line can stand there while a request waits for the user: [working] is false then.
 */
internal data class LiveTurnLayout(val headerIndex: Int?, val orphanSubagents: List<Subagent>, val thinkingLabel: String?, val working: Boolean = true) {
    val activeLabel: String? get() = thinkingLabel?.takeIf { working }
}

/** The open thread's captain role; a draft has none. */
internal fun openCaptain(state: ClientState, isDraft: Boolean): ThreadCaptain? =
    if (isDraft) null else state.threads.find { it.id == state.selectedThreadId }?.captain

/**
 * A captain's work is hidden, so one status line stands for all of it: no "Working for" header and no agent rows. Null for
 * any other thread, which [liveTurnLayout] describes. The captain's own status is often left from its last turn, so it stands
 * only while the captain works or asks something.
 */
internal fun captainLiveTurn(state: ClientState, captain: ThreadCaptain?, turnEnded: Boolean): LiveTurnLayout? {
    if (captain == null) return null
    val busy = if (state.activeRunId != null) !turnEnded
        else state.threads.find { it.id == state.selectedThreadId }?.activityRunStatus in liveRunStatuses
    val asking = state.requests.isNotEmpty()
    val working = busy && !asking
    val status = captain.status?.takeIf { it.isNotBlank() && (working || asking) }
    return LiveTurnLayout(null, emptyList(), status ?: if (working) "Working" else null, working)
}

/** Nothing was ever said here. A captain whose loaded rows are all hidden has said something. */
internal fun conversationIsNew(state: ClientState, entries: List<ConversationEntry>, captain: ThreadCaptain?): Boolean =
    entries.isEmpty() && state.activeRunId == null && (captain == null || (state.messages.isEmpty() && state.activities.isEmpty()))

internal fun liveTurnLayout(
    entries: List<ConversationEntry>, activeRunId: String?, roster: SubagentRoster?, subagents: List<Subagent>,
    streaming: Boolean, hasRequests: Boolean, turnEnded: Boolean = false,
): LiveTurnLayout = LiveTurnLayout(
    activeTurnHeaderIndex(entries, activeRunId),
    orphanSubagents(entries, roster, activeRunId != null),
    thinkingRowLabel(entries, activeRunId, subagents, streaming, hasRequests, turnEnded),
)

/** The live header's LazyColumn key: the key the run's fold takes once it settles (see [ConversationEntry.Work]). */
internal fun workingHeaderKey(activeRunId: String) = "run:$activeRunId"

/** T3 `timelineEntryStartsResponse`: a user prompt, or a notification that wakes the agent. */
private val ConversationEntry.startsResponse: Boolean get() = when (this) {
    is ConversationEntry.Message -> message.role == "user"
    is ConversationEntry.Activities -> activities.first().kind == "notification"
    else -> false
}

/** T3 `activeTurnHeaderIndex`: right after the latest response boundary, or the top when there is none. */
internal fun activeTurnHeaderIndex(entries: List<ConversationEntry>, activeRunId: String?): Int? =
    if (activeRunId == null) null else entries.indexOfLast { it.startsResponse } + 1

/** Subagent items render as agent rows, never as work groups. Grouping keeps them apart from other kinds. */
internal val ConversationEntry.Activities.isSubagentGroup: Boolean get() = activities.all { it.kind == "subagent" }

/**
 * The live record a `subagent` item reports on (by `subagentId`), else a stand-in built from the item itself so the row
 * still renders before the roster catches up.
 */
internal fun subagentForActivity(activity: ToolActivity, subagents: List<Subagent>): Subagent =
    activity.subagentId?.let { id -> subagents.firstOrNull { it.id == id } } ?: Subagent(
        id = activity.subagentId ?: activity.id, threadId = activity.sourceThreadId.orEmpty(), runId = activity.runId,
        title = activity.title.takeUnless { it.isBlank() || it.equals("subagent", ignoreCase = true) },
        prompt = activity.input.orEmpty(), status = activity.status, progress = activity.output,
        startedAt = activity.startedAt, completedAt = activity.completedAt,
    )

/** One row per agent, in item order; follow-up items for the same agent collapse onto its first row. */
internal fun subagentsForGroup(activities: List<ToolActivity>, subagents: List<Subagent>): List<Subagent> =
    activities.map { subagentForActivity(it, subagents) }.distinctBy { it.id }

/**
 * Roster agents the visible timeline does not show inline (no item yet, or only roster data), rendered as the same rows at
 * the end of the active turn. Without an active run only still-running agents stay.
 */
internal fun orphanSubagents(entries: List<ConversationEntry>, roster: SubagentRoster?, turnActive: Boolean): List<Subagent> {
    if (roster == null) return emptyList()
    val inline = entries.filterIsInstance<ConversationEntry.Activities>().filter { it.isSubagentGroup }
        .flatMap { group -> group.activities.map { it.subagentId ?: it.id } }.toSet()
    return roster.subagents.filter { it.id !in inline && (turnActive || it.isActive) }
}

/** T3 `subagentChildKey`: tasks sent to one child thread, here or on a linked machine, are one agent. */
private fun Subagent.childKey(): Any =
    childThreadId?.takeIf { it.isNotBlank() } ?: remoteChild?.let { it.environmentId to it.threadId } ?: id

/** T3 `waitingOnSubagentsLabel`. */
internal fun waitingOnSubagentsLabel(count: Int): String = if (count == 1) "Waiting on a subagent" else "Waiting on $count subagents"

/**
 * T3 thinking row: shown while a run is active, no message streams, no request waits on the user and the tail is not
 * already a live in-progress work row. Live agents at the very end of the run read "Waiting on a subagent" (T3
 * `runningSubagentsAtRunTail`), otherwise "Thinking". A run whose provider turn already ended (T3 `turnEnded`, for example
 * a `waiting` run draining checkpoints) is not thinking.
 */
internal fun thinkingRowLabel(
    entries: List<ConversationEntry>, activeRunId: String?, subagents: List<Subagent>, streaming: Boolean, hasRequests: Boolean,
    turnEnded: Boolean = false,
): String? {
    if (activeRunId == null || turnEnded || streaming || hasRequests) return null
    val last = entries.lastOrNull()
    if (last is ConversationEntry.Activities && !last.isSubagentGroup && last.activities.first().runId == activeRunId &&
        last.activities.any { it.visibleInGroup() && it.isRunning }) return null
    val waiting = mutableSetOf<Any>()
    for (entry in entries.asReversed()) {
        if (entry !is ConversationEntry.Activities || !entry.isSubagentGroup || entry.activities.first().runId != activeRunId) break
        subagentsForGroup(entry.activities, subagents).filter { it.isActive }.mapTo(waiting) { it.childKey() }
    }
    return if (waiting.isNotEmpty()) waitingOnSubagentsLabel(waiting.size) else "Thinking"
}

/** T3 `formatWorkingTimerNow`: whole seconds under a minute, then `formatDuration` ("1m 11s"). */
internal fun workingTimerLabel(elapsedMillis: Long): String {
    val seconds = elapsedMillis.coerceAtLeast(0) / 1000
    return if (seconds < 60) "${seconds}s" else formatSubagentDuration(seconds * 1000)
}

/** T3 `formatElapsedSeconds` (AgentElapsed): `"43s"`, `"2m 05s"`, `"1h 02m"`. */
internal fun formatAgentElapsed(elapsedMillis: Long): String {
    val seconds = elapsedMillis.coerceAtLeast(0) / 1000
    val minutes = seconds / 60
    if (minutes == 0L) return "${seconds}s"
    val hours = minutes / 60
    if (hours == 0L) return "${minutes}m ${(seconds % 60).toString().padStart(2, '0')}s"
    return "${hours}h ${(minutes % 60).toString().padStart(2, '0')}m"
}

/** T3 `STATUS_VISUALS` labels for the inline agent row. */
internal fun subagentTimelineStatusLabel(status: String): String = when (status) {
    "pending" -> "Queued"; "running" -> "Running"; "waiting" -> "Waiting"; "idle" -> "Idle · resumable"
    "completed" -> "Completed"; "failed" -> "Failed"; else -> "Stopped"
}

/** Progress such as "Running cd /repo && ./gradlew lint": the text after "Running" is a shell command, not prose. */
private val RAW_COMMAND = Regex("^(?:cd |export |[A-Za-z_][A-Za-z0-9_]*=|(?:ba|z)?sh -l?c |\\.{0,2}/)|&&| \\| ")

private fun shortenRunningCommand(detail: String): String {
    val command = detail.removePrefix("Running ")
    if (command == detail || !RAW_COMMAND.containsMatchIn(command)) return detail
    return "Running ${commandProgramName(command) ?: "command"}"
}

/**
 * One inline agent row (T3 `SubagentTimelineLink`): the second line is [modelLine] and [activity]; without a model it is the
 * agent's activity, or its status when it has none.
 */
internal data class SubagentTimelineRowUi(
    val id: String, val title: String, val detail: String?, val statusLabel: String, val elapsed: String?,
    val tone: SubagentTone, val driver: String, val openThreadId: String?, val runsOn: String?, val modelLine: String?,
) {
    /** The second line after the model. A completed agent with a model shows the model alone. */
    val activity: String? get() = when {
        modelLine == null -> detail ?: statusLabel
        tone == SubagentTone.Completed -> null
        else -> detail
    }
    /**
     * The trailing status label. With a model, the avatar dot and the timer already say running and completed. Without one
     * it is redundant when there is no detail: the second line holds it then.
     */
    val showStatus: Boolean get() = if (modelLine == null) detail != null else statusLabel != "Running" && tone != SubagentTone.Completed
    val failed: Boolean get() = tone == SubagentTone.Failed
    val accessibilityLabel: String get() = listOfNotNull(title, statusLabel, elapsed, modelLine, detail).joinToString(", ")
}

/** Only live progress is a command in flight; a result or failure text that starts with "Running" stays whole. */
private fun subagentRowDetail(subagent: Subagent): String? {
    val detail = subagentDetail(subagent) ?: return null
    return if (!subagent.isTerminal && !subagent.progress.isNullOrBlank()) shortenRunningCommand(detail) else detail
}

internal fun subagentTimelineRow(subagent: Subagent, now: Long, models: List<ModelOption> = emptyList()): SubagentTimelineRowUi = SubagentTimelineRowUi(
    id = subagent.id, title = subagentRowTitle(subagent),
    detail = subagentWorkflowSummary(subagent) ?: subagentRowDetail(subagent),
    statusLabel = subagentTimelineStatusLabel(subagent.status), elapsed = subagentElapsedMs(subagent, now)?.let(::formatAgentElapsed),
    tone = subagentTone(subagent.status), driver = subagent.driver, openThreadId = subagentOpenThreadId(subagent),
    runsOn = subagent.remoteChild?.let { it.label.ifBlank { it.environmentId } },
    modelLine = subagentShortModelLine(subagent, models),
)
