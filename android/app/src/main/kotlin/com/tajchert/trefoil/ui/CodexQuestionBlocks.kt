/* Adapted from T3 Code's shared codexQuestionBlocks (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.ui

private const val OPENER = ":::question_for_user"
private const val CLOSER = "\n:::"
private val openerRest = Regex("""(?:\{[^{}\n]*\})?[ \t\r]*""")
private val codeFence = Regex("""^ {0,3}(`{3,}|~{3,})([\s\S]*)$""")

private fun isSpace(char: Char) = char == ' ' || char in '\t'..'\r'

private fun endsInsideCodeFence(markdown: String): Boolean {
    var open: String? = null
    for (line in markdown.split('\n', '\r', '\u2028', '\u2029')) {
        val (marker, info) = codeFence.matchEntire(line)?.destructured ?: continue
        val current = open
        if (current == null) {
            if (marker[0] == '~' || '`' !in info) open = marker
        } else if (marker[0] == current[0] && marker.length >= current.length && info.isBlank()) open = null
    }
    return open != null
}

/**
 * Codex wraps a closing question in a `:::question_for_user` container. Its two marker lines become spaces, so the question
 * reads as plain markdown and every offset stays valid. Anything but one closed container ending the message is left as written.
 */
internal fun blankCodexQuestionFences(markdown: String): String {
    var end = markdown.length
    while (end > 0 && isSpace(markdown[end - 1])) end--
    val closer = end - CLOSER.length
    if (closer < 0 || !markdown.startsWith(CLOSER, closer)) return markdown
    val opener = markdown.lastIndexOf(OPENER, closer)
    if (opener < 0 || (opener > 0 && markdown[opener - 1] != '\n')) return markdown
    val openerEnd = markdown.indexOf('\n', opener)
    if (markdown.indexOf(CLOSER, openerEnd) != closer ||
        !openerRest.matches(markdown.substring(opener + OPENER.length, openerEnd)) ||
        endsInsideCodeFence(markdown.substring(0, opener))) return markdown
    return markdown.substring(0, opener) + " ".repeat(openerEnd - opener) +
        markdown.substring(openerEnd, closer + 1) + "   " + markdown.substring(end)
}
