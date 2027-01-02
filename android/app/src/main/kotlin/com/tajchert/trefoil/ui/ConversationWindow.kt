/* "Load earlier turns" windowing adapted from T3 Code's MessagesTimeline / ThreadFeed history control (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.ui

import com.tajchert.trefoil.core.model.HistoryLoadState
import com.tajchert.trefoil.core.model.ThreadHistoryState

/** User turns shown when a thread opens, and how many more each "Load earlier turns" tap reveals. */
internal const val TURN_WINDOW_PAGE = 10

/**
 * The visible tail of a timeline. [hiddenCount] entries (covering [hiddenTurns] user turns) precede [visible];
 * the "Load earlier turns" row shows only while [hasEarlier].
 */
internal data class TimelineWindow(val visible: List<ConversationEntry>, val hiddenCount: Int, val hiddenTurns: Int) {
    val hasEarlier: Boolean get() = hiddenCount > 0
}

/**
 * A user turn starts at a user prompt. Consecutive (stacked) prompts belong to the turn the first one opened, so a window
 * never separates them.
 */
internal val ConversationEntry.startsUserTurn: Boolean get() = this is ConversationEntry.Message && message.role == "user" && !stacked

/**
 * Client-side window over an already loaded timeline: the last [visibleTurns] user turns. A window starts at a turn
 * boundary, so it never cuts inside a turn; entries before the first prompt go with the first turn. [keepFrom] is an
 * entry index that must stay visible (the live turn, the "Working for" header): the window grows back to the turn holding
 * it.
 */
internal fun windowConversationTimeline(entries: List<ConversationEntry>, visibleTurns: Int, keepFrom: Int? = null): TimelineWindow {
    val all = TimelineWindow(entries, 0, 0)
    val starts = entries.indices.filter { entries[it].startsUserTurn }
    if (starts.size <= visibleTurns.coerceAtLeast(1)) return all
    var start = starts[starts.size - visibleTurns.coerceAtLeast(1)]
    if (keepFrom != null && keepFrom < start) start = starts.lastOrNull { it <= keepFrom } ?: 0
    val hiddenTurns = starts.count { it < start }
    if (hiddenTurns == 0) return all
    return TimelineWindow(entries.subList(start, entries.size), start, hiddenTurns)
}

/**
 * The earliest entry that belongs to live work: the "Working for" header position, the active run's first entry, or a
 * streaming message. Null when nothing is live.
 */
internal fun liveTimelineIndex(entries: List<ConversationEntry>, activeRunId: String?, headerIndex: Int?): Int? {
    val runStart = activeRunId?.let { run -> entries.indexOfFirst { it.belongsToRun(run) }.takeIf { it >= 0 } }
    val streaming = entries.indexOfFirst { it is ConversationEntry.Message && it.message.streaming }.takeIf { it >= 0 }
    return listOfNotNull(headerIndex, runStart, streaming).minOrNull()
}

private fun ConversationEntry.belongsToRun(runId: String): Boolean = when (this) {
    is ConversationEntry.Message -> message.runId == runId
    is ConversationEntry.Activities -> activities.any { it.runId == runId }
    is ConversationEntry.HtmlRender -> activity.runId == runId
    is ConversationEntry.SentMessage -> activity.runId == runId
    is ConversationEntry.Work -> this.runId == runId
}

/**
 * Where a list row at [anchorIndex] (below the "Load earlier turns" row) lands after the window grows from [before] to
 * [after]: the revealed entries are inserted above it, and the control row goes away once nothing is hidden. Rows that
 * are not timeline entries (the "Working for" header, trailing live rows) sit inside or after both windows, so they
 * shift by the same amount.
 */
internal fun prependedAnchorIndex(anchorIndex: Int, before: TimelineWindow, after: TimelineWindow): Int =
    anchorIndex + (before.hiddenCount - after.hiddenCount) - (if (before.hasEarlier && !after.hasEarlier) 1 else 0)

/**
 * The "Load earlier turns" window state. [requested] is the window size (initial page, taps, and any widening live work
 * forced) as of when the thread loaded with [seenTurns] turns; every turn that arrives later widens the window by one, so
 * a new prompt never pushes the oldest visible turn out. Null [seenTurns] means the thread has not loaded yet.
 */
internal data class TurnWindowState(val requested: Int = TURN_WINDOW_PAGE, val seenTurns: Int? = null) {
    private fun growth(turnCount: Int) = (turnCount - (seenTurns ?: turnCount)).coerceAtLeast(0)

    fun visibleTurns(turnCount: Int): Int = requested + growth(turnCount)

    /**
     * Records the shown [window] over [turnCount] turns: the first load sets [seenTurns], a rewind lowers it (so later
     * prompts widen from the shorter thread instead of sliding), and turns that live work pulled in become the floor,
     * so the window does not snap back when that work ends.
     */
    fun settled(turnCount: Int, window: TimelineWindow): TurnWindowState {
        val seen = when {
            turnCount <= 0 -> seenTurns // an empty refresh says nothing about the thread
            seenTurns == null -> turnCount
            else -> minOf(seenTurns, turnCount)
        }
        val next = copy(seenTurns = seen)
        val shown = turnCount - window.hiddenTurns
        return next.copy(requested = maxOf(requested, shown - next.growth(turnCount)))
    }

    /** One tap: [TURN_WINDOW_PAGE] more turns than are shown now (which may already exceed [requested]). */
    fun expanded(turnCount: Int, window: TimelineWindow): TurnWindowState =
        settled(turnCount, window).let { it.copy(requested = it.requested + TURN_WINDOW_PAGE) }

    /** At least the last [turns] turns, for a row Find has to show. */
    fun reaching(turnCount: Int, window: TimelineWindow, turns: Int): TurnWindowState =
        settled(turnCount, window).let { it.copy(requested = maxOf(it.requested, turns - it.growth(turnCount))) }
}

/** How close to the top of the list (in rows) the first visible row must be for the server history row to load by itself. */
internal const val HISTORY_TRIGGER_ITEMS = 3

/** What the server-history row at the top of the timeline shows. Absent (null) when there is nothing to load. */
internal enum class HistoryRowState { Idle, Loading, Error }

/**
 * The server-history row: shown only once the client [window] has revealed every loaded row, the server reports more
 * ([ThreadHistoryState.hasMore], or a failed load the reader can retry) and the selected thread is the one the state
 * describes. Hidden when the server cannot page.
 */
internal fun historyRowState(window: TimelineWindow, history: ThreadHistoryState, selectedThreadId: String?): HistoryRowState? {
    if (window.hasEarlier || !history.supported || selectedThreadId == null || history.threadId != selectedThreadId) return null
    return when (history.load) {
        HistoryLoadState.Loading -> HistoryRowState.Loading
        HistoryLoadState.Error -> HistoryRowState.Error
        HistoryLoadState.Idle -> if (history.hasMore) HistoryRowState.Idle else null
    }
}

/**
 * Automatic load: only from the idle row, when the reader is within [HISTORY_TRIGGER_ITEMS] rows of the top, and at most
 * once per [cursorKey] ([lastTriggeredKey] is the key already requested). An error is never retried automatically: the
 * row then shows Retry and the reader decides.
 */
internal fun shouldAutoLoadHistory(row: HistoryRowState?, firstVisibleIndex: Int, cursorKey: Int, lastTriggeredKey: Int?): Boolean =
    row == HistoryRowState.Idle && firstVisibleIndex <= HISTORY_TRIGGER_ITEMS && lastTriggeredKey != cursorKey

/** How many older pages in a row may load by themselves without showing anything; then the row waits for a tap. */
internal const val MAX_EMPTY_HISTORY_PAGES = 5

/**
 * Counts the pages in a row that put nothing above the first entry. A captain's pages can hold only hidden rows, and the
 * list then stays near its top, so without a limit one open would load the whole history.
 */
internal class EmptyHistoryPages {
    private var cursorKey: Int? = null
    private var firstEntry: String? = null
    private var count = 0
    val limitReached: Boolean get() = count >= MAX_EMPTY_HISTORY_PAGES

    /** The timeline as it is at [cursorKey]; a new key means a page arrived. */
    fun seen(cursorKey: Int, firstEntry: String?) {
        if (cursorKey == this.cursorKey) return
        count = if (this.cursorKey != null && firstEntry == this.firstEntry) count + 1 else 0
        this.cursorKey = cursorKey; this.firstEntry = firstEntry
    }
    fun reset() { count = 0 }
}

/**
 * Where the row the reader was looking at (entry key [anchorKey]) sits in the list now, or null when it is gone.
 * [rowShown] counts the server-history row above the entries; [headerAt] is the entry index the "Working for" header
 * precedes (the header is one more list item for every entry at or after it).
 */
internal fun historyAnchorIndex(anchorKey: Any?, entryKeys: List<String>, rowShown: Boolean, headerAt: Int? = null): Int? {
    val at = entryKeys.indexOf(anchorKey).takeIf { it >= 0 } ?: return null
    return at + (if (rowShown) 1 else 0) + (if (headerAt != null && at >= headerAt) 1 else 0)
}

/**
 * The list index to scroll back to after a page merged, or null when nothing needs doing: the anchor row is gone, or it
 * did not move because no rows landed above it (restoring then would only fight a drag or fling with last frame's offsets).
 */
internal fun historyAnchorRestore(oldIndex: Int, anchorKey: Any?, entryKeys: List<String>, rowShown: Boolean, headerAt: Int? = null): Int? =
    historyAnchorIndex(anchorKey, entryKeys, rowShown, headerAt)?.takeIf { it != oldIndex }
