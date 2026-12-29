/* Find in Thread request handling adapted from T3 Code's `useThreadFind` / `threadFind` (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.tajchert.trefoil.core.model.PendingThreadFind
import com.tajchert.trefoil.core.model.THREAD_SEARCH_QUERY_MAX
import com.tajchert.trefoil.core.model.ThreadFindMatch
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
    /** Goes up when the field should take focus. */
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
        state = ThreadFindState(open = true, query = query, navigation = state.navigation, focusRequests = state.focusRequests)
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
        state = ThreadFindState(navigation = state.navigation, focusRequests = state.focusRequests)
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
                // A refresh nobody asked for fails quietly; the last answer still stands.
                if (navigates && request === next) fail((e as? ThreadSearchException)?.failure ?: ThreadSearchFailure.Failed)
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
 * thread as any tap does; the Find survives that selection, and goes when another thread or a new draft is opened instead.
 */
internal class PendingFindHolder {
    var current by mutableStateOf<Pair<String, PendingThreadFind>?>(null)
        private set
    private var selected: String? = null
    private var drafting = false

    fun openAt(threadId: String, find: PendingThreadFind) { current = threadId to find }
    fun selecting(threadId: String) { if (current?.first != threadId) current = null }
    fun opened() { current = null }

    /** What is open now. Only a change counts: the old thread stays selected for a moment after [openAt]. */
    fun follow(threadId: String?, drafting: Boolean) {
        val changed = threadId != selected || (drafting && !this.drafting)
        selected = threadId; this.drafting = drafting
        if (changed && current != null && (drafting || (threadId != null && threadId != current?.first))) current = null
    }
}
