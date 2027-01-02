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
import com.tajchert.trefoil.core.model.isThreadMoveMessage

/** Whether this row draws the item Find names [entryId]: the message or activity itself, or a fold or group that holds it. */
internal fun ConversationEntry.holdsFindEntry(entryId: String): Boolean = when (this) {
    is ConversationEntry.Message -> message.id == entryId
    is ConversationEntry.Activities -> activities.any { it.id == entryId }
    is ConversationEntry.HtmlRender -> activity.id == entryId
    is ConversationEntry.SentMessage -> activity.id == entryId
    is ConversationEntry.Work -> entries.any { it.holdsFindEntry(entryId) }
}

/**
 * Whether this row scrolls the hit in [entryId] into view itself once it is composed (it has a [ThreadFindAnchor] for it); the
 * list brings any other row to the top. [folded]: inside "Worked for", which draws its entries plainly.
 */
internal fun ConversationEntry.placesFindHit(entryId: String, folded: Boolean = false): Boolean = when (this) {
    is ConversationEntry.Message -> folded || !(message.role == "user" && isThreadMoveMessage(message.id, message.linkedSender))
    is ConversationEntry.Activities -> when {
        isSubagentGroup -> folded
        !folded && activities.size == 1 && (activities[0].isRequestCard || activities[0].handoffRequest != null) -> false
        else -> activities.any { it.id == entryId && it.visibleInGroup() }
    }
    is ConversationEntry.HtmlRender -> false
    is ConversationEntry.SentMessage -> true
    is ConversationEntry.Work -> entries.any { it.holdsFindEntry(entryId) && it.placesFindHit(entryId, folded = true) }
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
 * [hidden]: the row is loaded but the conversation never draws it (a captain's work), so no older page can bring it.
 * [reading]: nothing of the thread is loaded yet.
 */
internal fun threadFindMove(
    entryId: String, entries: List<ConversationEntry>, window: TimelineWindow, history: ThreadHistoryState, threadId: String?,
    requested: Int?, sawLoading: Boolean, hidden: Boolean = false, reading: Boolean = entries.isEmpty(),
): ThreadFindMove {
    val index = entries.indexOfFirst { it.holdsFindEntry(entryId) }
    if (index >= window.hiddenCount) return ThreadFindMove.Scroll(index - window.hiddenCount)
    if (index >= 0) {
        val starts = entries.indices.filter { entries[it].startsUserTurn }
        val turn = starts.indexOfLast { it <= index }
        return ThreadFindMove.Widen(starts.size - turn.coerceAtLeast(0))
    }
    if (hidden) return ThreadFindMove.GiveUp(false)
    // The thread itself is still being read.
    if (reading || history.threadId != threadId) return ThreadFindMove.Wait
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
    /** Everything there is was loaded and the hit is not in it. */
    var missing by mutableStateOf(false)
        private set
    /** Not 0 while nothing shows that a load is running: a new number for each wait, which ends in [gaveUp] after a while. */
    var wait by mutableIntStateOf(0)
        private set
    private var waits = 0
    /** Goes up with [retry]. */
    var retries by mutableIntStateOf(0)
        private set
    private var claimed = 0
    private var target = 0
    var requestedCursor: Int? = null
        private set
    /** The history cursor that brought no page, so the next hit does not ask for it again. */
    private var exhausted: Int? = null
    var sawLoading = false
        private set
    /** A scroll of Find's own is running, not the reader's. */
    var scrolling = false
        private set

    /** Starts over for a new [navigation]; the same one goes on. */
    fun begin(navigation: Int) {
        if (target == navigation) return
        target = navigation; requestedCursor = exhausted; sawLoading = exhausted != null; stop()
    }
    fun requested(cursor: Int) { requestedCursor = cursor; sawLoading = false; loading = true; missing = false; wait = ++waits }
    fun waiting(historyLoading: Boolean) {
        loading = true; missing = false
        if (historyLoading) { sawLoading = true; wait = 0 } else if (wait == 0) wait = ++waits
    }
    fun arrived(navigation: Int) { stop(); arrivedAt = navigation }
    fun gaveUp() { stop(); failed = true }
    fun notThere(cursor: Int) { stop(); missing = true; if (requestedCursor == cursor) exhausted = cursor }
    /** Tries again after a failed load. */
    fun retry() { stop(); requestedCursor = null; exhausted = null; sawLoading = false; loading = true; retries++ }
    fun stop() { loading = false; failed = false; missing = false; wait = 0 }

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
