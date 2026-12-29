package com.tajchert.trefoil.core.model

/* Message search and Find in Thread, adapted from T3 Code `threadSearch.ts`, `threadFind.ts` and `threadFindStore.ts` (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */

/** Upstream query cap for both searches; longer text is cut before it is sent. */
const val THREAD_SEARCH_QUERY_MAX = 200

enum class MessageSearchSource { User, Assistant }

/** One thread whose messages match (`orchestration.searchThreads`). Older servers omit [quality] and [messageId]. */
data class MessageSearchMatch(
    val threadId: String, val projectId: String, val source: MessageSearchSource, val snippet: String,
    val messageCreatedAt: String? = null, val quality: Double? = null, val messageId: String? = null,
)

/** [threads] are rows of matching older settled threads that a slim shell does not hold. */
data class MessageSearchResult(val matches: List<MessageSearchMatch>, val threads: List<ThreadSummary> = emptyList())

/** Text around the hit to start at, each at most 256 characters. */
data class ThreadFindNear(val before: String, val after: String)
/** The message (or activity) and its hit Find starts from. */
data class ThreadFindStart(val entryId: String, val occurrence: Int = 0, val near: ThreadFindNear? = null)
/** A hit: [entryId] is a message id, or a turn item id for anything else; [occurrence] counts within that entry. */
data class ThreadFindMatch(val entryId: String, val runId: String?, val occurrence: Int)
data class ThreadFindResult(val totalMatches: Int, val activeIndex: Int, val match: ThreadFindMatch?)
/** What Find opens on: a search result's words and place. */
data class PendingThreadFind(val query: String, val start: ThreadFindStart? = null)

enum class ThreadSearchFailure { Offline, Unsupported, Failed }
class ThreadSearchException(val failure: ThreadSearchFailure, message: String) : Exception(message)

/** Whether the server can search messages for [query]: it needs a word of three letters (two for CJK). */
fun isMessageSearchable(query: String): Boolean = false

/** Sorted, non-overlapping ranges of [snippet] to emphasise for [query]. */
fun messageSearchRanges(snippet: String, query: String): List<IntRange> = emptyList()

/** Every hit of [query] in rendered [text], in order, as the server's Find counts them. */
fun threadFindRanges(text: String, query: String): List<IntRange> = emptyList()

/** The Find a tapped message result opens. */
fun findForMessageMatch(match: MessageSearchMatch, query: String): PendingThreadFind = PendingThreadFind(query)
