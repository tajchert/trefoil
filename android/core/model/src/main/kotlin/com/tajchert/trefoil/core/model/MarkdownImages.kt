/* Image source classification adapted from T3 Code shared/markdownLinks.ts (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.core.model

/**
 * A markdown link or image destination with its optional title: `(<path with spaces>)`, `(/plain/path "title")`, or an
 * unbracketed absolute path with spaces, which agents often write (`(/Users/me/h4b spisok.jpg)`). Groups 1–3 hold the
 * destination in those three forms.
 */
const val MARKDOWN_DESTINATION =
    "\\(\\s*(?:<([^>\\n]+)>|([^\\s)]+)|(/[^)\\n\"]*[^\\s)\"]))(?:\\s+[\"'][^\\n]*?[\"'])?\\s*\\)"

/** `![alt](destination)`: group 1 is the alt text, groups 2–4 the destination forms of [MARKDOWN_DESTINATION]. */
const val MARKDOWN_IMAGE = "!\\[([^\\]\\n]*)]$MARKDOWN_DESTINATION"

private val markdownImageRegex = Regex(MARKDOWN_IMAGE)
private val directSource = Regex("^(?:https?:|data:|blob:|//)", RegexOption.IGNORE_CASE)

/** The destination a [MARKDOWN_DESTINATION]-terminated match captured, whichever form it used. */
fun markdownDestination(match: MatchResult): String {
    val groups = match.groups
    val first = groups.size - 3
    return (first until groups.size).firstNotNullOfOrNull { groups[it]?.value }.orEmpty()
}

/**
 * The host file an image (or link) destination names, or null when it is not a conservative absolute file path. Mirrors T3's
 * `classifyMarkdownImageSource` for absolute paths only: one `<…>` pair is stripped, a `file:` URL becomes its path, `?query` and
 * `#fragment` go before percent-decoding. Network URLs, `~/`, relative paths and other schemes return null; Trefoil has no
 * reliable working directory to resolve relative paths against.
 */
fun markdownImageHostPath(destination: String): String? {
    var source = destination.trim()
    if (source.startsWith('<') && source.endsWith('>')) source = source.substring(1, source.length - 1)
    if (source.isEmpty() || source.startsWith('#') || source.startsWith('?') || directSource.containsMatchIn(source)) return null
    val path = if (source.startsWith("file:", ignoreCase = true)) {
        val rest = splitSearchAndHash(source.substring(5))
        when {
            rest.startsWith("///") -> rest.substring(2)
            rest.startsWith("//localhost/", ignoreCase = true) -> rest.substring("//localhost".length)
            rest.startsWith("//") -> return null
            else -> rest
        }.let(::decodePercent)
    } else decodePercent(splitSearchAndHash(source))
    if (!path.startsWith('/')) return null
    return absoluteFile(path)
}

/** Markdown images in assistant prose that render as their own block, as host references shaped exactly like [remoteFiles]. */
fun ConversationMessage.inlineImageReferences(): List<RemoteFileReference> {
    if (role != "assistant") return emptyList()
    val visible = maskedProse(text, maskCommands = false)
    // Inline code shows its text, never an image.
    Regex("`+[^`\\n]*`+").findAll(String(visible)).forEach { m -> for (i in m.range) if (visible[i] != '\n') visible[i] = ' ' }
    val prose = String(visible)
    return markdownImageRegex.findAll(prose).filter { match ->
        val lineStart = prose.lastIndexOf('\n', match.range.first) + 1
        val line = prose.substring(lineStart, prose.indexOf('\n', match.range.first).let { if (it < 0) prose.length else it })
        // Lists, quotes, headings and tables show an image as its label, so the trailing file list keeps it.
        !blockLabelLine.containsMatchIn(line) && '|' !in line && !(match.range.first > 0 && prose[match.range.first - 1] == '\\')
    }.mapNotNull { match -> markdownImageHostPath(markdownDestination(match)) }
        .map { RemoteFileReference(path = it, fileName = it.substringAfterLast('/')) }
        .distinctBy { it.identity }
        .toList()
}

// A leading space reads as a list continuation in the renderer, so it also stays a label.
private val blockLabelLine = Regex("^(?:\\s|#{1,6}\\s|>|[-*+]\\s|\\d{1,9}[.)]\\s)")

private fun splitSearchAndHash(value: String): String = value.substringBefore('#').substringBefore('?')

private fun decodePercent(value: String): String =
    try { java.net.URLDecoder.decode(value.replace("+", "%2B"), Charsets.UTF_8) } catch (_: Exception) { value }
