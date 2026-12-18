package com.tajchert.trefoil.ui.files

import com.tajchert.trefoil.core.model.WorkspaceFileKind

/** Past this many characters Copy is off: a clipboard transaction that large can fail (`TransactionTooLargeException`). */
internal const val FILES_COPY_MAX_CHARS = 150_000

/** Past this many characters Markdown is shown as source: composing it all at once on the main thread would stall the UI. */
internal const val FILES_MARKDOWN_MAX_CHARS = 200_000

/** A source line longer than this is cut into rows of this length, so a minified one-line file is never one giant Text. */
internal const val FILES_LINE_MAX_CHARS = 4_000

internal fun canCopyContents(contents: String): Boolean = contents.length <= FILES_COPY_MAX_CHARS

/** Whether [kind] can only be shown as source because it is too big to render. */
internal fun forcedSource(kind: WorkspaceFileKind, contents: String): Boolean =
    kind == WorkspaceFileKind.Markdown && contents.length > FILES_MARKDOWN_MAX_CHARS

/** One displayed row of source: [number] is the 1-based source line, null for the continuation of a cut line. */
internal data class CodeRow(val number: Int?, val text: String)

/** [contents] as rows: one per line, a line longer than [FILES_LINE_MAX_CHARS] continues on unnumbered rows. */
internal fun codeRows(contents: String): List<CodeRow> {
    val rows = ArrayList<CodeRow>()
    var number = 0
    var start = 0
    while (start <= contents.length) {
        val end = contents.indexOf('\n', start).let { if (it < 0) contents.length else it }
        number++
        var from = start
        var first = true
        do {
            val to = minOf(end, from + FILES_LINE_MAX_CHARS)
            rows += CodeRow(if (first) number else null, contents.substring(from, to))
            first = false
            from = to
        } while (from < end)
        start = end + 1
    }
    return rows
}
