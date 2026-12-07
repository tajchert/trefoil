/* Image source classification adapted from T3 Code shared/markdownLinks.ts (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.core.model

/**
 * A markdown link or image destination with its optional `"title"` or `'title'`, on one line: `(<path with spaces>)`,
 * `(/plain/path(1).png "title")`, or an unbracketed absolute path with spaces, which agents often write
 * (`(/Users/me/h4b spisok.jpg)`). Groups 1–3 hold the destination in those three forms. Bare forms allow one level of balanced
 * parentheses. Every run is bounded so a long unclosed line stays linear.
 */
const val MARKDOWN_DESTINATION =
    "\\([ \\t]*(?:<([^>\\n]{1,1024})>|((?:[^\\s()]|\\([^\\s()]{0,256}\\)){1,1024})|(/(?:[^()\\n\"']|\\([^()\\n\"']{0,256}\\)){0,1024}))" +
        "(?:[ \\t]+(?:\"[^\"\\n]{0,256}\"|'[^'\\n]{0,256}'))?[ \\t]*\\)"

/** `![alt](destination)`: group 1 is the alt text, groups 2–4 the destination forms of [MARKDOWN_DESTINATION]. */
const val MARKDOWN_IMAGE = "!\\[([^\\]\\n]{0,1024})]$MARKDOWN_DESTINATION"

private val directSource = Regex("^(?:https?:|data:|blob:|//)", RegexOption.IGNORE_CASE)

/** The destination a [MARKDOWN_DESTINATION]-terminated match captured, whichever form it used. */
fun markdownDestination(match: MatchResult): String {
    val groups = match.groups
    val first = groups.size - 3
    return (first until groups.size).firstNotNullOfOrNull { groups[it]?.value }.orEmpty().trim()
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

private fun splitSearchAndHash(value: String): String = value.substringBefore('#').substringBefore('?')

private fun decodePercent(value: String): String =
    try { java.net.URLDecoder.decode(value.replace("+", "%2B"), Charsets.UTF_8) } catch (_: Exception) { value }
