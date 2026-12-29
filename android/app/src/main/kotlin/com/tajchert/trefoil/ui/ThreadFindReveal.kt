package com.tajchert.trefoil.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.tajchert.trefoil.core.model.HistoryLoadState
import com.tajchert.trefoil.core.model.ThreadFindStart
import com.tajchert.trefoil.core.model.ThreadHistoryState

/** Whether this row draws the item Find names [entryId]: the message or activity itself, or a fold or group that holds it. */
internal fun ConversationEntry.holdsFindEntry(entryId: String): Boolean = when (this) {
    is ConversationEntry.Message -> message.id == entryId
    is ConversationEntry.Activities -> activities.any { it.id == entryId }
    is ConversationEntry.HtmlRender -> activity.id == entryId
    is ConversationEntry.Work -> entries.any { it.holdsFindEntry(entryId) }
}

/** Rows that scroll the hit into view themselves once they are composed; the list only has to bring the others to the top. */
internal val ConversationEntry.placesFindHit: Boolean get() = when (this) {
    is ConversationEntry.Message, is ConversationEntry.Work -> true
    is ConversationEntry.Activities -> !isSubagentGroup && activities.none { it.isRequestCard || it.handoffRequest != null }
    is ConversationEntry.HtmlRender -> false
}

/** The next thing to do to get a hit's row on screen. */
internal sealed interface ThreadFindMove {
    /** The row is in the visible window, at [position]. */
    data class Scroll(val position: Int) : ThreadFindMove
    /** The row is loaded but behind "Load earlier turns": show at least [turns]. */
    data class Widen(val turns: Int) : ThreadFindMove
    data object LoadHistory : ThreadFindMove
    data object Wait : ThreadFindMove
    /** The row cannot be reached; [failed] when loading older messages went wrong, so trying again may help. */
    data class GiveUp(val failed: Boolean) : ThreadFindMove
}

/**
 * Decides one step towards the row of [entryId]. [requested] is the history cursor Find already asked a page for and
 * [sawLoading] whether that load was seen running, so a load that ends without a new page is not asked for again.
 */
internal fun threadFindMove(
    entryId: String, entries: List<ConversationEntry>, window: TimelineWindow, history: ThreadHistoryState, threadId: String?,
    requested: Int?, sawLoading: Boolean,
): ThreadFindMove {
    val index = entries.indexOfFirst { it.holdsFindEntry(entryId) }
    if (index >= window.hiddenCount) return ThreadFindMove.Scroll(index - window.hiddenCount)
    if (index >= 0) {
        val starts = entries.indices.filter { entries[it].startsUserTurn }
        val turn = starts.indexOfLast { it <= index }
        return ThreadFindMove.Widen(starts.size - turn.coerceAtLeast(0))
    }
    // The thread itself is still being read.
    if (entries.isEmpty() || history.threadId != threadId) return ThreadFindMove.Wait
    return when (history.load) {
        HistoryLoadState.Loading -> ThreadFindMove.Wait
        // An error from before Find asked is worth one try.
        HistoryLoadState.Error -> if (requested == history.cursorKey) (if (sawLoading) ThreadFindMove.GiveUp(true) else ThreadFindMove.Wait) else ThreadFindMove.LoadHistory
        HistoryLoadState.Idle -> when {
            !history.supported || !history.hasMore -> ThreadFindMove.GiveUp(false)
            requested != history.cursorKey -> ThreadFindMove.LoadHistory
            sawLoading -> ThreadFindMove.GiveUp(false)
            else -> ThreadFindMove.Wait
        }
    }
}

/** Where a Find opened by hand starts: the first message whose row is on screen, or the nearest one above it. */
internal fun threadFindStart(shown: List<ConversationEntry>, visibleKeys: Set<Any>): ThreadFindStart? {
    val first = shown.indexOfFirst { it.key in visibleKeys }
    if (first < 0) return null
    val visible = shown.drop(first).firstOrNull { it is ConversationEntry.Message && it.key in visibleKeys }
    val message = visible ?: shown.take(first).lastOrNull { it is ConversationEntry.Message } ?: return null
    return ThreadFindStart((message as ConversationEntry.Message).message.id)
}

/**
 * One conversation's way to the current hit, by navigation number ([ThreadFindState.navigation]). The conversation gets the
 * row on screen and calls [arrived]; then the row that draws the hit [claim]s it, once, and scrolls to the exact words.
 */
@Stable
internal class ThreadFindReveal {
    var arrivedAt by mutableIntStateOf(0)
        private set
    /** Older messages are being loaded for the hit. */
    var loading by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set
    /** Goes up with [retry]. */
    var retries by mutableIntStateOf(0)
        private set
    private var claimed = 0
    private var target = 0
    var requestedCursor: Int? = null
        private set
    var sawLoading = false
        private set
    /** A scroll of Find's own is running, not the reader's. */
    var scrolling = false
        private set

    /** Starts over for a new [navigation]; the same one goes on. */
    fun begin(navigation: Int) {
        if (target == navigation) return
        target = navigation; requestedCursor = null; sawLoading = false; loading = false; failed = false
    }
    fun requested(cursor: Int) { requestedCursor = cursor; sawLoading = false; loading = true }
    fun waiting(historyLoading: Boolean) { if (historyLoading) sawLoading = true; loading = true }
    fun arrived(navigation: Int) { loading = false; failed = false; arrivedAt = navigation }
    fun gaveUp(failed: Boolean) { loading = false; this.failed = failed }
    /** Tries again after a failed load. */
    fun retry() { requestedCursor = null; sawLoading = false; failed = false; loading = true; retries++ }
    fun stop() { loading = false; failed = false }

    fun isClaimed(navigation: Int): Boolean = claimed == navigation
    fun claim(navigation: Int): Boolean = if (claimed == navigation) false else { claimed = navigation; true }

    suspend fun scroll(block: suspend () -> Unit) {
        scrolling = true
        try { block() } finally { scrolling = false }
    }
}

/** Opens a fold for the current hit when it [holds] it, once per navigation: the reader can close it again. */
@Composable
internal fun OpenForThreadFind(holds: (String) -> Boolean, open: () -> Unit) {
    val find = LocalThreadFindHighlight.current ?: return
    val entryId = find.active?.entryId ?: return
    if (!holds(entryId)) return
    LaunchedEffect(find.navigation, entryId) { if (!find.reveal.isClaimed(find.navigation)) open() }
}
