// Adapted from T3 Code `packages/client-runtime/src/searchQueryHistory.ts` (MIT, Copyright (c) T3 Tools Inc.).
package com.tajchert.trefoil.core.model

/** How many recent searches one machine keeps. */
const val SEARCH_HISTORY_LIMIT = 10

/** [history] with [query] in front: trimmed, a blank one ignored, an earlier copy moved rather than repeated. */
fun rememberSearchQuery(history: List<String>, query: String): List<String> {
    val trimmed = query.trim()
    if (trimmed.isEmpty()) return history
    return (listOf(trimmed) + history.filter { it != trimmed }).take(SEARCH_HISTORY_LIMIT)
}
