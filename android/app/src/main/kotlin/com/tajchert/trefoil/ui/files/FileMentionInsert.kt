package com.tajchert.trefoil.ui.files

import com.tajchert.trefoil.ui.joinComposerText
import com.tajchert.trefoil.ui.splitComposerText

/**
 * A file the Files browser asked the composer to mention, for one thread of one machine. The composer consumes it once and
 * only when that thread is the one it is showing, so a mention never lands in another thread's draft.
 */
internal data class FileMentionInsert(val environmentId: String, val threadId: String, val mention: String)

/**
 * [text] with [mention] (`@path` or `@"quoted path"`, see `workspaceFileMention`) added after the words, once; null when the
 * result would not fit [maxLength]. Trefoil's draft is plain text, so the mention is an inline token the agent reads, where
 * upstream's composer also attaches a structured mention record.
 */
internal fun addFileMention(text: String, mention: String, maxLength: Int): String? {
    val parts = splitComposerText(text)
    val words = parts.words
    if (hasMentionToken(words, mention)) return text
    val glue = if (words.isEmpty() || words.last().isWhitespace()) "" else " "
    val next = joinComposerText(words + glue + mention + " ", parts.citations, parts.references)
    return if (next.length > maxLength) null else next
}

/** Whether [mention] already stands as its own whitespace-delimited token in [words]. */
private fun hasMentionToken(words: String, mention: String): Boolean {
    var from = 0
    while (true) {
        val at = words.indexOf(mention, from)
        if (at < 0) return false
        val before = at == 0 || words[at - 1].isWhitespace()
        val end = at + mention.length
        val after = end == words.length || words[end].isWhitespace()
        if (before && after) return true
        from = at + 1
    }
}
