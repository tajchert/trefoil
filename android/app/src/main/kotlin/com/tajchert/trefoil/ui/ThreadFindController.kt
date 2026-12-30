/* Find in Thread request handling adapted from T3 Code's `useThreadFind` / `threadFind` (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.setValue
import com.tajchert.trefoil.core.model.PendingThreadFind
import com.tajchert.trefoil.core.model.THREAD_SEARCH_QUERY_MAX
import com.tajchert.trefoil.core.model.ThreadFindMatch
import com.tajchert.trefoil.core.model.ThreadFindNear
import com.tajchert.trefoil.core.model.ThreadFindResult
import com.tajchert.trefoil.core.model.ThreadFindStart
import com.tajchert.trefoil.core.model.ThreadSearchException
import com.tajchert.trefoil.core.model.ThreadSearchFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal const val THREAD_FIND_DEBOUNCE_MS = 100L
internal const val THREAD_FIND_REFRESH_MS = 300L

internal enum class ThreadFindStatus { Idle, Loading, Ready, Failed }

/** [query] exactly as the client sends it: trimmed and cut to the server's limit, never through a surrogate pair. */
internal fun threadFindWords(query: String): String {
    val trimmed = query.trim()
    val head = trimmed.take(THREAD_SEARCH_QUERY_MAX)
    return (if (head.length < trimmed.length && head.last().isHighSurrogate()) head.dropLast(1) else head).trim()
}

internal data class ThreadFindState(
    val open: Boolean = false, val query: String = "", val status: ThreadFindStatus = ThreadFindStatus.Idle,
    /** The last answer for [query]; kept while a step to another hit is on its way. */
    val result: ThreadFindResult? = null,
    val failure: ThreadSearchFailure? = null,
    /** Goes up with every answer the reader asked for (typed, stepped, opened), never with a refresh. */
    val navigation: Int = 0,
    /** Answer [navigation] found a hit to scroll to. */
    val landed: Boolean = false,
    /** Goes up each time the reader opens Find by hand; 0 leaves the focus where it is. */
    val focusRequests: Int = 0,
) {
    /** What is searched for and marked. */
    val words: String get() = threadFindWords(query)
    val match: ThreadFindMatch? get() = result?.match
    val canStep: Boolean get() = (result?.totalMatches ?: 0) > 0 && match != null
}

/**
 * Find in one thread: the words, the current hit and the one request that counts. A newer request always replaces an older
 * one. Used from one thread (the UI's); failures carry no words.
 */
internal class ThreadFindController(
    private val scope: CoroutineScope,
    initial: ThreadFindState = ThreadFindState(),
    private val debounceMs: Long = THREAD_FIND_DEBOUNCE_MS, private val refreshMs: Long = THREAD_FIND_REFRESH_MS,
    private val search: suspend (query: String, start: ThreadFindStart?, offset: Int) -> ThreadFindResult,
) {
    private data class Request(val query: String, val start: ThreadFindStart?, val offset: Int)

    var state by mutableStateOf(initial)
        private set
    private var request: Request? = null
    private var job: Job? = null
    private var refreshTimer: Job? = null
    private var changedMeanwhile = false
    private var available = true

    /** Opens the bar, or focuses it when it is open. */
    fun open() { state = state.copy(open = true, focusRequests = state.focusRequests + 1) }

    /** Opens on a search result: its words and its hit. The field does not take focus, so no keyboard covers the hit. */
    fun openAt(find: PendingThreadFind) {
        val query = threadFindWords(find.query)
        cancel()
        state = ThreadFindState(open = true, query = query, navigation = state.navigation)
        if (query.isNotBlank()) navigate(Request(query, find.start, 0), 0)
    }

    /** New words; [start] is where the reader is. */
    fun setQuery(text: String, start: () -> ThreadFindStart?) {
        val query = text.take(THREAD_SEARCH_QUERY_MAX)
        if (!state.open || query == state.query) return
        // Only a space at either end: the same search.
        if (state.query.isNotBlank() && threadFindWords(query) == state.words) { state = state.copy(query = query); return }
        cancel()
        state = state.copy(query = query, result = null, status = ThreadFindStatus.Idle, failure = null, landed = false)
        if (query.isNotBlank()) navigate(Request(state.words, start(), 0), debounceMs)
    }

    /** [delta] hits on; the server wraps round. Steps taken before the answer add up. */
    fun step(delta: Int) {
        val match = state.match
        if (!state.open || !state.canStep || match == null) return
        val pending = request?.takeIf { state.status == ThreadFindStatus.Loading }
        navigate(if (pending != null) pending.copy(offset = pending.offset + delta) else Request(state.words, match.place(), delta), 0)
    }

    fun retry() { request?.let { if (state.open) navigate(it, 0) } }

    /** Rows changed while Find is open: counts again soon, at most once per [refreshMs]. */
    fun contentChanged() {
        if (!state.open || state.query.isBlank() || refreshTimer != null) return
        refreshTimer = scope.launch {
            delay(refreshMs)
            refreshTimer = null
            refresh()
        }
    }

    /** False while the machine cannot answer: a request on its way is dropped, and asked again once it can. An answer already here stays. */
    fun setAvailable(value: Boolean) {
        if (available == value) return
        available = value
        if (!state.open || state.query.isBlank()) return
        if (value) { if (state.status == ThreadFindStatus.Failed) retry() else contentChanged() }
        else { cancel(); if (state.status == ThreadFindStatus.Loading) fail(ThreadSearchFailure.Offline) }
    }

    fun close() {
        cancel()
        request = null
        state = ThreadFindState(navigation = state.navigation)
    }

    /** The conversation went away: nothing more is asked, and [state] stays as it is for [saved]. */
    fun dispose() = cancel()

    /** The open Find for saved instance state: its words, then the current hit. Null while closed. */
    fun saved(): ArrayList<String>? = if (!state.open) null else arrayListOf(state.query).apply { (state.match?.place() ?: request?.start)?.let { add(it.entryId); add("${it.occurrence}") } }

    /** Opens a [saved] Find again. It is counted once [setAvailable] says so, without moving the reader or taking focus. */
    fun restore(saved: List<String>) {
        val query = saved.firstOrNull() ?: return
        available = false
        state = ThreadFindState(open = true, query = query)
        if (query.isNotBlank()) request = Request(state.words, saved.getOrNull(1)?.let { ThreadFindStart(it, saved.getOrNull(2)?.toIntOrNull() ?: 0) }, 0)
    }

    private fun refresh() {
        if (!state.open || !available || state.status == ThreadFindStatus.Failed) return
        if (job?.isActive == true) { changedMeanwhile = true; return }
        val next = state.match?.let { Request(state.words, it.place(), 0) } ?: request ?: return
        request = next
        run(next, 0, navigates = false)
    }

    private fun navigate(next: Request, waitMs: Long) {
        request = next
        job?.cancel()
        if (!available) { fail(ThreadSearchFailure.Offline); return }
        state = state.copy(status = ThreadFindStatus.Loading, failure = null)
        run(next, waitMs, navigates = true)
    }

    private fun run(next: Request, waitMs: Long, navigates: Boolean) {
        job = scope.launch {
            if (waitMs > 0) delay(waitMs)
            val result = try {
                search(next.query, next.start, next.offset)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A refresh nobody asked for fails quietly while the last answer still stands.
                if ((navigates || state.result == null) && request === next) fail((e as? ThreadSearchException)?.failure ?: ThreadSearchFailure.Failed)
                null
            }
            if (request !== next) return@launch
            if (result != null) state = state.copy(status = ThreadFindStatus.Ready, result = result, failure = null,
                navigation = state.navigation + if (navigates) 1 else 0, landed = if (navigates) result.match != null else state.landed)
            job = null
            if (changedMeanwhile) { changedMeanwhile = false; contentChanged() }
        }
    }

    private fun fail(failure: ThreadSearchFailure) { state = state.copy(status = ThreadFindStatus.Failed, failure = failure) }

    private fun cancel() {
        job?.cancel(); job = null
        refreshTimer?.cancel(); refreshTimer = null
        changedMeanwhile = false
    }

    private fun ThreadFindMatch.place() = ThreadFindStart(entryId, occurrence)
}

/**
 * The Find of a tapped message result until its thread's conversation takes it. The list calls [openAt] and then selects the
 * thread as any tap does; the Find survives that one selection, and goes with any later one or a new draft.
 */
internal class PendingFindHolder(restored: Pair<String, PendingThreadFind>? = null) {
    var current by mutableStateOf(restored)
        private set
    /** [openAt] was called and its own selection has not come yet. */
    private var handingOver = false
    private var selected: String? = null
    private var drafting = false

    fun openAt(threadId: String, find: PendingThreadFind) { current = threadId to find; handingOver = true }
    fun selecting(threadId: String) {
        if (!handingOver || current?.first != threadId) current = null
        handingOver = false
    }
    fun opened() { current = null }

    /** What is open now. Only a change counts: the old thread stays selected for a moment after [openAt]. */
    fun follow(threadId: String?, drafting: Boolean) {
        val changed = threadId != selected || (drafting && !this.drafting)
        selected = threadId; this.drafting = drafting
        if (changed && current != null && (drafting || (threadId != null && threadId != current?.first))) current = null
    }

    companion object {
        /** A Find still waiting (offline) outlives a rotation. */
        val Saver = listSaver<PendingFindHolder, Any?>(
            save = { holder -> holder.current?.let { (id, find) -> listOf(id, find.query, find.start?.entryId, find.start?.occurrence, find.start?.near?.before, find.start?.near?.after) } ?: emptyList() },
            restore = { saved ->
                val near = (saved[4] as String?)?.let { ThreadFindNear(it, saved[5] as String) }
                PendingFindHolder((saved[0] as String) to PendingThreadFind(saved[1] as String, (saved[2] as String?)?.let { ThreadFindStart(it, saved[3] as Int, near) }))
            },
        )
    }
}
