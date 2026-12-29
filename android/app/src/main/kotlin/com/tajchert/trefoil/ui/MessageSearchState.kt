package com.tajchert.trefoil.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.tajchert.trefoil.core.model.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.cancellation.CancellationException

internal const val MESSAGE_SEARCH_DEBOUNCE_MS = 200L

/** The text rules of message search, from core; tests and previews pass their own. */
internal data class MessageSearchRules(
    val searchable: (String) -> Boolean = ::isMessageSearchable,
    val ranges: (snippet: String, query: String) -> List<IntRange> = ::messageSearchRanges,
    val find: (MessageSearchMatch, String) -> PendingThreadFind = ::findForMessageMatch,
)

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

    suspend fun search(projectId: String?, query: String, ask: suspend (query: String, projectId: String?) -> MessageSearchResult) {
        val typed = query.trim()
        delay(MESSAGE_SEARCH_DEBOUNCE_MS)
        val next = try {
            ask(typed, projectId).let { MessageSearchAnswer(projectId, typed, it.matches, it.threads) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            if ((failure as? ThreadSearchException)?.failure == ThreadSearchFailure.Unsupported) {
                unsupported = true
                return
            }
            MessageSearchAnswer(projectId, typed, error = (failure as? ThreadSearchException)?.message ?: "Message search failed")
        }
        currentCoroutineContext().ensureActive()
        answer = next
    }
}
