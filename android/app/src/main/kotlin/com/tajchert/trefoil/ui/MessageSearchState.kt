package com.tajchert.trefoil.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.tajchert.trefoil.core.model.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

internal const val MESSAGE_SEARCH_DEBOUNCE_MS = 200L
/** A write is not awaited here, so the search run after one gives the server time to apply it. */
internal const val MESSAGE_SEARCH_AFTER_WRITE_MS = 1_000L

/** The text rules of message search, from core; tests and previews pass their own. */
internal data class MessageSearchRules(
    val searchable: (String) -> Boolean = ::isMessageSearchable,
    val ranges: (snippet: String, query: String) -> List<IntRange> = ::messageSearchRanges,
    val find: (MessageSearchMatch, String) -> PendingThreadFind = ::findForMessageMatch,
)

/** One instance, so the list's `remember`s keyed on the rules hold. */
internal val CoreMessageSearchRules = MessageSearchRules()

/** What the server said for [query] in [projectId]'s scope; [error] is set when it could not answer. */
internal data class MessageSearchAnswer(
    val projectId: String?, val query: String,
    val matches: List<MessageSearchMatch> = emptyList(), val threads: List<ThreadSummary> = emptyList(), val error: String? = null,
)

/** What the list shows. [query] is the one [matches] answer, which lags the typed one while [searching]. */
internal data class MessageSearchShown(
    val query: String = "", val matches: Map<String, MessageSearchMatch> = emptyMap(), val threads: List<ThreadSummary> = emptyList(),
    val searching: Boolean = false, val error: String? = null,
)

/**
 * T3 `visibleThreadSearch`: the typed query's own answer once it arrived, else the previous matches while the query only
 * grew or shrank, so rows do not blink on every keystroke. [eligible] is false when message search cannot run.
 */
internal fun shownMessageSearch(eligible: Boolean, projectId: String?, query: String, answer: MessageSearchAnswer?): MessageSearchShown {
    if (!eligible) return MessageSearchShown()
    val typed = query.trim()
    val held = answer?.takeIf { it.projectId == projectId } ?: return MessageSearchShown(searching = true)
    fun shown(searching: Boolean, error: String? = null) =
        MessageSearchShown(held.query, held.matches.distinctBy { it.threadId }.associateBy { it.threadId }, held.threads, searching, error)
    if (held.query == typed) return shown(searching = false, error = held.error)
    val current = typed.lowercase().straightApostrophes()
    val before = held.query.lowercase().straightApostrophes()
    return if (current.startsWith(before) || before.startsWith(current)) shown(searching = true) else MessageSearchShown(searching = true)
}

/**
 * Message search for one machine and one live connection: a new one is made when either changes, which drops the answer and
 * the "server cannot search" verdict. The caller cancels [search] when the query or project changes, so the latest wins.
 */
internal class MessageSearchController(initial: MessageSearchAnswer? = null) {
    var answer by mutableStateOf(initial)
        private set
    var unsupported by mutableStateOf(false)
        private set
    /** Bumped by [askAgain]; the caller restarts [search] when it changes. */
    var round by mutableIntStateOf(0)
        private set
    private var pause = MESSAGE_SEARCH_DEBOUNCE_MS
    private val seenHeld = mutableSetOf<String>()

    /** The same query once more, after a refresh or a write. A failed answer goes at once, so the list shows it is searching. */
    fun askAgain(afterMs: Long = MESSAGE_SEARCH_DEBOUNCE_MS) {
        pause = afterMs
        if (answer?.error != null) answer = null
        round++
    }

    /**
     * [rows] of the answer without those the shell held after it and has dropped since: they were deleted or archived, and
     * the answer's copy must not bring them back.
     */
    fun stillListed(rows: List<ThreadSummary>, held: List<ThreadSummary>): List<ThreadSummary> {
        if (rows.isEmpty()) return rows
        val ids = held.mapTo(HashSet()) { it.id }
        rows.forEach { if (it.id in ids) seenHeld += it.id }
        return rows.filter { it.id in ids || it.id !in seenHeld }
    }

    suspend fun search(projectId: String?, query: String, ask: suspend (query: String, projectId: String?) -> MessageSearchResult) {
        val typed = query.trim()
        val wait = pause
        pause = MESSAGE_SEARCH_DEBOUNCE_MS
        delay(wait)
        val next = try {
            ask(typed, projectId).let { MessageSearchAnswer(projectId, typed, it.matches, it.threads) }
        } catch (failure: Exception) {
            // Our own cancellation ends here. A CancellationException of the call's own (its timeout) is a failed answer.
            currentCoroutineContext().ensureActive()
            if ((failure as? ThreadSearchException)?.failure == ThreadSearchFailure.Unsupported) {
                unsupported = true
                return
            }
            MessageSearchAnswer(projectId, typed, error = (failure as? ThreadSearchException)?.message ?: "Message search failed")
        }
        currentCoroutineContext().ensureActive()
        seenHeld.clear()
        answer = next
    }
}
