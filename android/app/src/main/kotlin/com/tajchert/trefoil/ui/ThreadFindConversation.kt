package com.tajchert.trefoil.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.staticCompositionLocalOf
import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.ui.shell.RegisterShortcut
import com.tajchert.trefoil.ui.shell.ShortcutId
import com.tajchert.trefoil.ui.shell.ShortcutRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay

/** What Find starts as; only a static preview, where no shortcut can open it, sets this. */
internal val LocalInitialThreadFind = staticCompositionLocalOf { ThreadFindState() }

/** How long Find waits for a thread or a page that shows no sign of loading. */
private const val REVEAL_WAIT_MS = 10_000L

/** Find for the open conversation, not a [draft] or the [readOnly] inspector: opens from the shortcut, the menu and a tapped message result. */
@Composable
internal fun rememberThreadFind(state: ClientState, draft: Any?, readOnly: Boolean, scope: CoroutineScope): ThreadFindController {
    val threadId = if (draft == null && !readOnly) state.selectedThreadId else null
    val ui = LocalThreadSearch.current
    val environmentId = state.environment?.id
    val connected = state.connection == ConnectionStatus.Connected
    val canFind = ui.findInThread != null && threadId != null && environmentId != null && connected
    val call by rememberUpdatedState(ui.findInThread)
    val dark by rememberUpdatedState(Tf.colors.isDark)
    val initial = LocalInitialThreadFind.current
    val create = {
        ThreadFindController(scope, initial) { query, start, offset ->
            val search = call
            if (search == null || environmentId == null || threadId == null) throw ThreadSearchException(ThreadSearchFailure.Unsupported, "Find is unavailable")
            search(environmentId, threadId, query, start, offset, dark)
        }
    }
    val find = rememberSaveable(environmentId, threadId, saver = Saver<ThreadFindController, ArrayList<String>>({ it.saved() }, { create().apply { restore(it) } })) { create() }
    DisposableEffect(find) { onDispose { find.dispose() } }
    LaunchedEffect(find, canFind) { find.setAvailable(canFind) }
    RegisterShortcut(ShortcutId.FindInThread, enabled = canFind) { find.open() }
    val pending = ui.pendingFind
    if (pending != null && threadId != null && ui.pendingThreadId == threadId) LaunchedEffect(find, pending, canFind, connected) {
        if (canFind) find.openAt(pending)
        // Connected without Find: the thread is open, which is all this server can do.
        if (connected) ui.onPendingFindOpened()
    }
    if (find.state.open) {
        val first = remember(find) { booleanArrayOf(true) }
        LaunchedEffect(find, state.messages, state.activities) { if (first[0]) first[0] = false else find.contentChanged() }
    }
    return find
}

/**
 * Kept, like the rest of Find, out of `Conversation`: one more `state.environment?.id` or `&&` directly in that function multiplies
 * the smart-cast facts the Kotlin compiler tracks there, and it runs out of memory.
 */
@Composable
internal fun rememberThreadFindReveal(state: ClientState, composerKey: Any?): ThreadFindReveal = remember(state.environment?.id, composerKey) { ThreadFindReveal() }

/** The marks for the open Find, or null: closed, or no words yet. */
@Composable
internal fun rememberThreadFindHighlight(find: ThreadFindState, reveal: ThreadFindReveal): ThreadFindHighlight? {
    val ranges = LocalThreadFindRanges.current
    if (!find.open || find.query.isBlank()) return null
    val words = find.words
    return remember(words, ranges, find.match, find.navigation, reveal) { ThreadFindHighlight(words, ranges, find.match, find.navigation, reveal) }
}

/** The list item of the entry at [position] of the window: rows above it are "Load earlier" and the "Working" header. */
internal fun threadFindListIndex(position: Int, earlierRow: Boolean, liveHeaderAt: Int?): Int =
    position + (if (earlierRow) 1 else 0) + (if (liveHeaderAt != null && position >= liveHeaderAt) 1 else 0)

/** Brings the current hit's row on screen, one [threadFindMove] per change of the timeline; [show] scrolls to a position of the window. */
@Composable
internal fun RevealThreadFindHit(
    find: ThreadFindState, reveal: ThreadFindReveal, state: ClientState, captain: ThreadCaptain?, entries: List<ConversationEntry>, window: TimelineWindow, history: ThreadHistoryState,
    onRequestTurns: (Int) -> Unit, onLoadHistory: () -> Unit, show: suspend (entryId: String, position: Int) -> Unit,
) {
    if (!find.open) return
    DisposableEffect(reveal) { onDispose { reveal.stop() } }
    val entryId = find.match?.entryId?.takeIf { find.landed && find.status == ThreadFindStatus.Ready }
    val hidden = remember(entryId, state.messages, state.activities, captain?.promotedAt) { entryId != null && hiddenByCaptain(entryId, state.messages, state.activities, captain) }
    // A captain's loaded rows can all be hidden; any other thread without a row is still being read.
    val reading = entries.isEmpty() && (captain == null || (state.messages.isEmpty() && state.activities.isEmpty()))
    LaunchedEffect(reveal, find.navigation, entryId, entries, window, history, reveal.retries, hidden, reading) {
        if (entryId == null) { reveal.stop(); return@LaunchedEffect }
        if (reveal.arrivedAt == find.navigation) return@LaunchedEffect
        reveal.begin(find.navigation)
        if (reveal.failed) return@LaunchedEffect
        when (val move = threadFindMove(entryId, entries, window, history, state.selectedThreadId, reveal.requestedCursor, reveal.sawLoading, hidden, reading)) {
            is ThreadFindMove.Scroll -> { reveal.scroll { show(entryId, move.position) }; reveal.arrived(find.navigation) }
            is ThreadFindMove.Widen -> onRequestTurns(move.turns)
            ThreadFindMove.LoadHistory -> { reveal.requested(history.cursorKey); onLoadHistory() }
            ThreadFindMove.Wait -> reveal.waiting(history.load == HistoryLoadState.Loading)
            is ThreadFindMove.GiveUp -> if (move.failed) reveal.gaveUp() else reveal.notThere(history.cursorKey)
        }
    }
    // Apart from the moves above: a reply that streams meanwhile must not start the wait over.
    val wait = reveal.wait
    if (wait != 0) LaunchedEffect(reveal, wait) { delay(REVEAL_WAIT_MS); reveal.gaveUp() }
}

/** Brings the entry at [position] on screen; a row that places the hit itself is left alone when it is there already. */
internal suspend fun LazyListState.showForFind(shown: List<ConversationEntry>, entryId: String, position: Int, earlierRow: Boolean, liveHeaderAt: Int?) {
    val entry = shown[position]
    val row = layoutInfo.visibleItemsInfo.find { it.key == entry.key }
    val whole = row != null && row.offset >= layoutInfo.viewportStartOffset && row.offset + row.size <= layoutInfo.viewportEndOffset
    if (row == null || (!whole && !entry.placesFindHit(entryId))) scrollToItem(threadFindListIndex(position, earlierRow, liveHeaderAt))
}

/** Find is scrolling and the list keeps its row by key, so nothing else may move it. */
internal fun ThreadFindReveal.holdsScroll(list: LazyListState): Boolean = scrolling && list.layoutInfo.visibleItemsInfo.firstOrNull()?.key != LOAD_HISTORY_KEY

@Composable
internal fun ConversationFindBar(find: ThreadFindController, reveal: ThreadFindReveal, start: () -> ThreadFindStart?) {
    val state = find.state
    if (state.open) ThreadFindBar(state, onQuery = { find.setQuery(it, start) }, onStep = find::step,
        onRetry = { if (state.status == ThreadFindStatus.Failed) find.retry() else reveal.retry() }, onClose = find::close, loadingHit = reveal.loading, hitFailed = reveal.failed, hitMissing = reveal.missing)
}

/** The app's one [PendingFindHolder], told what is open: opening another thread or a draft by any way drops a waiting Find. */
@Composable
internal fun rememberPendingFind(state: ClientState, draft: Any?): PendingFindHolder {
    val pending = rememberSaveable(state.environment?.id, saver = PendingFindHolder.Saver) { PendingFindHolder() }
    pending.follow(state.selectedThreadId, drafting = draft != null)
    return pending
}

/** One instance until something in it changes: it is a static local, so a new one recomposes the list and the conversation. */
@Composable
internal fun rememberThreadSearchUi(
    state: ClientState, searchMessages: (suspend (String, String, String?) -> MessageSearchResult)?,
    findInThread: (suspend (String, String, String, ThreadFindStart?, Int, Boolean) -> ThreadFindResult)?, pending: PendingFindHolder,
): ThreadSearchUi {
    val find = findInThread.takeIf { state.threadFindSupported }
    val current = pending.current
    return remember(searchMessages, find, pending, current) { ThreadSearchUi(searchMessages, pending::openAt, find, current?.first, current?.second, pending::opened) }
}

/** The overflow menu's "Find in thread"; null hides it. */
internal fun ThreadSearchUi.findAction(live: Boolean, draft: Any?, registry: ShortcutRegistry): (() -> Unit)? =
    if (findInThread != null && live && draft == null) ({ registry.action(ShortcutId.FindInThread)?.invoke() }) else null
