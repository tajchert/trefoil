package com.tajchert.trefoil.ui

import com.tajchert.trefoil.core.model.unwrapLinkDestination
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tajchert.trefoil.core.model.MARKDOWN_IMAGE
import com.tajchert.trefoil.core.model.RemoteFileReference
import com.tajchert.trefoil.core.model.markdownDestination
import com.tajchert.trefoil.core.model.markdownImageHostPath
import com.tajchert.trefoil.ui.adaptive.TfIconButton
import kotlin.math.roundToInt

internal data class MarkdownBlock(val text: String, val code: Boolean = false, val language: String = "")
private val fenceRegex = Regex("^(`{3,}|~{3,})(.*)$")
internal fun markdownBlocks(text: String): List<MarkdownBlock> {
    val result = mutableListOf<MarkdownBlock>()
    val lines = mutableListOf<String>()
    var code = false
    var language = ""
    var fenceCharacter = '`'
    var fenceLength = 0
    fun flush() { if (lines.isNotEmpty()) { result += MarkdownBlock(lines.joinToString("\n"), code, language); lines.clear() } }
    text.lines().forEach { line ->
        val trimmed = line.trimStart()
        // Only a line that starts with a fence character can be a fence; skip the regex for every other line.
        val fence = if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) fenceRegex.matchEntire(trimmed) else null
        val marker = fence?.groupValues?.get(1)
        if (!code && marker != null) {
            flush()
            code = true
            fenceCharacter = marker.first()
            fenceLength = marker.length
            language = fence.groupValues[2].trim()
        } else if (code && marker != null && marker.first() == fenceCharacter && marker.length >= fenceLength && fence.groupValues[2].isBlank()) {
            flush()
            code = false
            language = ""
        } else if (!code && line.isBlank()) flush() else lines += line
    }
    flush()
    return result
}

internal enum class MdAlign { Start, Center, End }
@Immutable
internal data class MdListItem(val depth: Int, val marker: String, val checked: Boolean?, val text: String)

/** Parsed nodes are never mutated after the parser builds them (the lists are not exposed), so they are stable for Compose and shared by [MarkdownParseCache]. */
@Immutable
internal sealed interface MdNode {
    @Immutable data class Code(val text: String, val language: String) : MdNode
    @Immutable data class Heading(val level: Int, val text: String) : MdNode
    @Immutable data class Paragraph(val text: String) : MdNode
    @Immutable data class ListBlock(val items: List<MdListItem>) : MdNode
    @Immutable data class Quote(val text: String) : MdNode
    @Immutable data object Rule : MdNode
    @Immutable data class Table(val header: List<String>, val align: List<MdAlign>, val rows: List<List<String>>) : MdNode
    /** A paragraph image, drawn as its own block; [destination] is raw (host path, URL or relative). */
    @Immutable data class Image(val alt: String, val destination: String) : MdNode
}

private val ruleRegex = Regex("^\\s{0,3}([-*_])(\\s*\\1){2,}\\s*$")
private val headingRegex = Regex("^\\s{0,3}(#{1,6})\\s+(.*?)(\\s+#+)?\\s*$")
private val listRegex = Regex("^(\\s*)([-*+]|\\d{1,9}[.)])\\s+(.*)$")
private val quoteRegex = Regex("^\\s{0,3}>\\s?(.*)$")
private val taskRegex = Regex("^\\[([ xX])]\\s+(.*)$")
private val separatorCell = Regex("^:?-+:?$")

/** Splits a table row on unescaped pipes; `\|` becomes a literal pipe inside the cell. */
internal fun splitTableRow(line: String): List<String> {
    var s = line.trim()
    if (s.startsWith("|")) s = s.substring(1)
    if (s.endsWith("|") && !s.endsWith("\\|")) s = s.dropLast(1)
    val cells = mutableListOf<String>()
    val cell = StringBuilder()
    var i = 0
    while (i < s.length) {
        val ch = s[i]
        if (ch == '\\' && i + 1 < s.length && s[i + 1] == '|') { cell.append('|'); i += 2; continue }
        if (ch == '|') { cells += cell.toString().trim(); cell.clear() } else cell.append(ch)
        i++
    }
    cells += cell.toString().trim()
    return cells
}

private fun isTableStart(lines: List<String>, i: Int): Boolean {
    if (i + 1 >= lines.size || !lines[i].contains('|') || !lines[i + 1].contains('-')) return false
    val sep = splitTableRow(lines[i + 1])
    return sep.all { separatorCell.matches(it) } && sep.size == splitTableRow(lines[i]).size
}

private fun startsBlock(lines: List<String>, i: Int): Boolean {
    val line = lines[i]
    return ruleRegex.matches(line) || headingRegex.matches(line) || listRegex.matches(line) || quoteRegex.matches(line) || isTableStart(lines, i)
}

internal fun parseProse(lines: List<String>): List<MdNode> {
    val out = mutableListOf<MdNode>()
    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        if (line.isBlank()) { i++; continue }
        val heading = headingRegex.matchEntire(line)
        when {
            ruleRegex.matches(line) -> { out += MdNode.Rule; i++ }
            heading != null -> { out += MdNode.Heading(heading.groupValues[1].length, heading.groupValues[2]); i++ }
            isTableStart(lines, i) -> {
                val header = splitTableRow(line)
                val align = splitTableRow(lines[i + 1]).map { c ->
                    when { c.startsWith(":") && c.endsWith(":") -> MdAlign.Center; c.endsWith(":") -> MdAlign.End; else -> MdAlign.Start }
                }
                i += 2
                val rows = mutableListOf<List<String>>()
                while (i < lines.size && lines[i].isNotBlank() && lines[i].contains('|')) {
                    val cells = splitTableRow(lines[i])
                    rows += List(header.size) { cells.getOrElse(it) { "" } }
                    i++
                }
                out += MdNode.Table(header, align, rows)
            }
            quoteRegex.matches(line) -> {
                val quoted = mutableListOf<String>()
                while (i < lines.size) { val m = quoteRegex.matchEntire(lines[i]) ?: break; quoted += m.groupValues[1]; i++ }
                out += MdNode.Quote(quoted.joinToString("\n"))
            }
            listRegex.matches(line) -> {
                val items = mutableListOf<MdListItem>()
                val indents = mutableListOf<Int>()
                while (i < lines.size) {
                    val current = lines[i]
                    val m = listRegex.matchEntire(current)
                    if (m != null && !ruleRegex.matches(current)) {
                        val indent = m.groupValues[1].replace("\t", "    ").length
                        while (indents.isNotEmpty() && indent < indents.last()) indents.removeAt(indents.lastIndex)
                        if (indents.isEmpty() || indent > indents.last()) indents += indent
                        val marker = m.groupValues[2]
                        val task = taskRegex.matchEntire(m.groupValues[3])
                        items += MdListItem((indents.size - 1).coerceAtMost(3), if (marker.first().isDigit()) marker else "•",
                            task?.let { it.groupValues[1] != " " }, task?.groupValues?.get(2) ?: m.groupValues[3])
                        i++
                    } else if (current.isNotBlank() && current.first().isWhitespace() && !startsBlock(lines, i) && items.isNotEmpty()) {
                        items[items.lastIndex] = items.last().let { it.copy(text = it.text + "\n" + current.trim()) }
                        i++
                    } else break
                }
                out += MdNode.ListBlock(items)
            }
            else -> {
                val para = mutableListOf(line.trimEnd())
                i++
                while (i < lines.size && lines[i].isNotBlank() && !startsBlock(lines, i)) { para += lines[i].trimEnd(); i++ }
                out += splitParagraphImages(para.joinToString("\n"))
            }
        }
    }
    return out
}

/**
 * Every top-level image in a paragraph becomes its own block, as T3 draws them on their own line; blank leftovers are dropped.
 * The scan uses the inline grammar, so an image inside code, an escape, a link or an emphasis span stays inline (as its label).
 */
internal fun splitParagraphImages(text: String): List<MdNode> {
    if (!text.contains("![")) return listOf(MdNode.Paragraph(text))
    val out = mutableListOf<MdNode>()
    var cursor = 0
    fun prose(end: Int) { text.substring(cursor, end).trim().takeIf { it.isNotEmpty() }?.let { out += MdNode.Paragraph(it) } }
    inlineRegex.findAll(text).filter { it.groups[INLINE_IMAGE_ALT] != null }.forEach { m ->
        prose(m.range.first)
        out += MdNode.Image(m.groups[INLINE_IMAGE_ALT]!!.value, markdownDestination(m))
        cursor = m.range.last + 1
    }
    prose(text.length)
    return out
}

/** What an image shows when it is not drawn: its alt text, else the file name, else the destination. */
internal fun imageLabel(alt: String, destination: String): String = alt.trim().ifEmpty {
    val path = markdownImageHostPath(destination) ?: destination.trim().removeSurrounding("<", ">").substringBefore('?').substringBefore('#')
    path.trimEnd('/').substringAfterLast('/').ifEmpty { destination.trim() }
}

/** Whether [MdImage] draws this image: a host file and a loader to fetch it. Dedup and rendered text follow the same rule. */
internal fun drawsImageInline(node: MdNode.Image, hasLoader: Boolean): Boolean = hasLoader && markdownImageHostPath(node.destination) != null

/** The single line an image shows when it is not drawn. */
internal fun imageLabelLine(node: MdNode.Image): String = IMAGE_LABEL_PREFIX + imageLabel(node.alt, node.destination)
private const val IMAGE_LABEL_PREFIX = "Image: "

/** Host images the markdown draws in place, shaped exactly like [remoteFiles] references so identities match. */
internal fun inlineImageReferences(markdown: String): List<RemoteFileReference> = parseMarkdown(markdown)
    .filterIsInstance<MdNode.Image>()
    .mapNotNull { markdownImageHostPath(it.destination) }
    .map { RemoteFileReference(path = it, fileName = it.substringAfterLast('/')) }
    .distinctBy { it.identity }

/** The nodes of one block. Blocks never depend on each other (they split at blank lines outside a fence), so each parses alone. */
internal fun parseMarkdownBlock(block: MarkdownBlock): List<MdNode> =
    if (block.code) listOf(MdNode.Code(block.text, block.language)) else parseProse(block.text.lines())

/** The reference parse, with no cache: [parseMarkdown] must always equal it. */
internal fun parseMarkdownUncached(text: String): List<MdNode> = markdownBlocks(text).flatMap(::parseMarkdownBlock)

/**
 * Parses [text] block by block through [MarkdownParseCache]. While a reply streams only its last (open) block changes between
 * frames, so every earlier block is a cache hit and only the tail is parsed again. The result equals [parseMarkdownUncached].
 */
internal fun parseMarkdown(text: String): List<MdNode> {
    val blocks = markdownBlocks(text)
    val out = ArrayList<MdNode>(blocks.size + 4)
    blocks.forEachIndexed { index, block -> out += MarkdownParseCache.nodes(block, last = index == blocks.lastIndex) }
    return out
}

/**
 * Process-wide LRU of parsed markdown blocks keyed by the block itself (text, fence flag, language), shared by every message,
 * reasoning card and issue body. Bounded by entries and by total characters so a long transcript cannot grow it without limit.
 * The last block of a message may still be growing, so it goes to a small separate tail LRU (a few messages stay visible at
 * once, each with its own open last block) instead of the main one and joins that only once a later block follows it:
 * streaming frames never evict the finished blocks. Safe from any thread; the parse runs outside the lock.
 */
internal object MarkdownParseCache {
    private const val MAX_ENTRIES = 512
    private const val MAX_CHARS = 2_000_000
    private const val MAX_TAILS = 32
    private const val MAX_TAIL_CHARS = MAX_CHARS / 4
    private val entries = LinkedHashMap<MarkdownBlock, List<MdNode>>(64, .75f, true)
    private val tails = LinkedHashMap<MarkdownBlock, List<MdNode>>(16, .75f, true)
    private var chars = 0
    private var tailChars = 0
    private var hitCount = 0
    private var missCount = 0

    fun nodes(block: MarkdownBlock, last: Boolean): List<MdNode> {
        synchronized(this) {
            entries[block]?.let { hitCount++; return it }
            val tail = if (last) tails[block] else tails.remove(block)?.also { tailChars -= block.text.length }
            if (tail != null) {
                hitCount++
                if (!last) put(block, tail)
                return tail
            }
            missCount++
        }
        val parsed = parseMarkdownBlock(block)
        synchronized(this) {
            if (last) putTail(block, parsed) else put(block, parsed)
        }
        return parsed
    }

    private fun putTail(block: MarkdownBlock, nodes: List<MdNode>) {
        if (block.text.length > MAX_TAIL_CHARS) return
        if (tails.put(block, nodes) == null) tailChars += block.text.length
        val iterator = tails.entries.iterator()
        while ((tails.size > MAX_TAILS || tailChars > MAX_TAIL_CHARS) && iterator.hasNext()) {
            val eldest = iterator.next()
            tailChars -= eldest.key.text.length
            iterator.remove()
        }
    }

    private fun put(block: MarkdownBlock, nodes: List<MdNode>) {
        // A single huge block would flush everything else; it is parsed each time instead.
        if (block.text.length > MAX_CHARS / 4) return
        if (entries.put(block, nodes) == null) chars += block.text.length
        val iterator = entries.entries.iterator()
        while ((entries.size > MAX_ENTRIES || chars > MAX_CHARS) && iterator.hasNext()) {
            val eldest = iterator.next()
            chars -= eldest.key.text.length
            iterator.remove()
        }
    }

    /** Lookups served from the cache and parses done since the last [reset], for tests and measurement. */
    @get:Synchronized val hits: Int get() = hitCount
    @get:Synchronized val misses: Int get() = missCount
    @get:Synchronized val size: Int get() = entries.size

    @Synchronized fun reset() {
        entries.clear(); tails.clear(); chars = 0; tailChars = 0; hitCount = 0; missCount = 0
    }
}

private const val INLINE_IMAGE_ALT = 14
/** What a URL written on its own starts with: the web, or a T3 thread link. */
private const val URL_START = "(?:https?://|t3-thread://v[12]/)"
private const val BARE_URL = "(?<![\\w/])$URL_START[^\\s<>`]+"
private val inlineRegex = Regex(
    "\\\\([\\\\`*_{}\\[\\]()#+\\-.!|~>])" +                      // 1 escape
        "|(?<!(?<!\\\\)`)(`+)(?!`)([\\s\\S]+?)(?<!`)\\2(?!`)" +       // 2,3 code: closed by a run of the same length
        "|\\[((?:[^\\[\\]]|\\[[^\\]]*])+)]\\(\\s*(?:([^)\\s]+)(?:\\s+\"[^\"]*\")?\\s*)?\\)" + // 4,5 link
        "|<($URL_START[^\\s<>]+)>|($BARE_URL)" +                    // 6,7 autolink, bare URL
        "|\\*\\*\\*(?=\\S)(.+?)(?<=\\S)\\*\\*\\*" +                // 8 bold italic
        "|\\*\\*(?=\\S)(.+?)(?<=\\S)\\*\\*|(?<!\\w)__(?=\\S)(.+?)(?<=\\S)__(?!\\w)" + // 9,10 bold
        "|~~(?=\\S)(.+?)(?<=\\S)~~" +                              // 11 strike
        "|\\*(?=\\S)([^*]+?)(?<=\\S)\\*|(?<!\\w)_(?=\\S)([^_]+?)(?<=\\S)_(?!\\w)" + // 12,13 italic
        "|$MARKDOWN_IMAGE")                                        // 14 alt, 15-17 destination

private val bareUrlRegex = Regex(BARE_URL, RegexOption.IGNORE_CASE)

/** Drops sentence punctuation, markdown markers and unbalanced closers a bare URL match swallowed. */
internal fun trimBareUrl(raw: String): String {
    var end = raw.length
    while (end > 0) {
        val ch = raw[end - 1]
        val open = when (ch) { ')' -> '('; ']' -> '['; '}' -> '{'; else -> null }
        val drop = if (open != null) raw.substring(0, end).let { u -> u.count { it == ch } > u.count { it == open } } else ch in ".,;:!?'\"*_~|"
        if (!drop) break
        end--
    }
    return raw.substring(0, end)
}

/** Ranges of bare http(s) and thread link URLs in plain text. */
internal fun bareUrlRanges(text: String): List<IntRange> = if (!text.contains("://")) emptyList() else bareUrlRegex.findAll(text).mapNotNull { m ->
    val url = trimBareUrl(m.value)
    if (url.substringAfter("://").isEmpty()) null else m.range.first until m.range.first + url.length
}.toList()

private fun AnnotatedString.Builder.appendLink(url: String, c: TrefoilColors, onLink: (String) -> Unit, content: AnnotatedString.Builder.() -> Unit) =
    withLink(LinkAnnotation.Clickable(url, TextLinkStyles(SpanStyle(color = c.accent)), { onLink(url) })) { content() }

/**
 * A link to [url]: a thread link opens in the app when [threads] can, a web link goes to [onLink], and anything else (a
 * `t3-thread:` link nothing here can open) is left as its text.
 */
private fun AnnotatedString.Builder.appendUrl(url: String, c: TrefoilColors, threads: ((ThreadLink) -> Unit)?, onLink: (String) -> Unit, content: AnnotatedString.Builder.() -> Unit) {
    val thread = if (threads != null) parseThreadLink(url) else null
    when {
        thread != null -> appendLink(url, c, { threads?.invoke(thread) }, content)
        isSafeLink(url) -> appendLink(url, c, onLink, content)
        else -> content()
    }
}

/** Plain text (no markdown) with bare URLs made tappable. */
@Composable
internal fun rememberLinkified(text: String): AnnotatedString {
    val c = Tf.colors
    val uri = LocalUriHandler.current
    val threads = LocalThreadLinks.current
    return remember(text, c, threads) {
        buildAnnotatedString {
            var cursor = 0
            bareUrlRanges(text).forEach { r ->
                append(text.substring(cursor, r.first))
                val url = text.substring(r)
                appendUrl(url, c, threads, { runCatching { uri.openUri(it) } }) { append(url) }
                cursor = r.last + 1
            }
            append(text.substring(cursor))
        }
    }
}

internal fun isSafeLink(url: String) = url.startsWith("http://", true) || url.startsWith("https://", true)

/**
 * Whether [inlineRegex] can match at all: every alternative starts with one of these characters or is a bare URL (`://`).
 * Plain sentences, the common case, skip the regex scan.
 */
private fun mayHaveInlineMarkup(text: String): Boolean {
    for (ch in text) if (ch == '\\' || ch == '`' || ch == '[' || ch == '<' || ch == '*' || ch == '_' || ch == '~' || ch == '!') return true
    return text.contains("://")
}

private fun AnnotatedString.Builder.appendInline(text: String, c: TrefoilColors, codeSize: TextUnit, codeBg: Color, files: FileLinks? = null, threads: ((ThreadLink) -> Unit)? = null, onLink: (String) -> Unit) {
    if (!mayHaveInlineMarkup(text)) { append(text); return }
    var cursor = 0
    inlineRegex.findAll(text).forEach { m ->
        append(text.substring(cursor, m.range.first))
        val g = m.groups
        fun inner(s: String) = appendInline(s, c, codeSize, codeBg, files, threads, onLink)
        when {
            g[1] != null -> append(g[1]!!.value)
            g[3] != null -> withStyle(SpanStyle(fontFamily = MonoFamily, fontSize = codeSize, background = codeBg)) { append(codeSpanText(g[3]!!.value)) }
            g[4] != null -> {
                val url = unwrapLinkDestination(g[5]?.value.orEmpty())
                // Nowhere to go: the label stands alone, except in `![alt]()`, which stays as written.
                if (g[5] == null) {
                    if (text.getOrNull(m.range.first - 1) == '!') append(m.value) else inner(g[4]!!.value)
                } else if (isSafeLink(url) || parseThreadLink(url) != null) {
                    appendUrl(url, c, threads, onLink) { inner(g[4]!!.value) }
                } else {
                    val file = files?.resolve?.invoke(url)
                    // A file link opens in the app; it never reaches [onLink], which hands links to the platform.
                    if (file != null) appendLink(file, c, { files.open(file) }) { inner(g[4]!!.value) } else inner(g[4]!!.value)
                }
            }
            g[6] != null -> g[6]!!.value.let { url -> appendUrl(url, c, threads, onLink) { append(url) } }
            g[7] != null -> {
                // Trimmed punctuation and markers go back to the scanner, so `**https://x**` still closes its bold.
                val url = trimBareUrl(g[7]!!.value)
                if (url.substringAfter("://").isEmpty()) append(url) else appendUrl(url, c, threads, onLink) { append(url) }
                cursor = m.range.first + url.length
                return@forEach
            }
            g[8] != null -> withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, fontStyle = FontStyle.Italic)) { inner(g[8]!!.value) }
            g[9] != null || g[10] != null -> withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { inner((g[9] ?: g[10])!!.value) }
            g[11] != null -> withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) { inner(g[11]!!.value) }
            // Lists, quotes, headings and cells name an image instead of drawing it.
            g[12] == null && g[13] == null -> withStyle(SpanStyle(fontStyle = FontStyle.Italic, color = c.muted)) { append(imageLabel(g[14]!!.value, markdownDestination(m))) }
            else -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { inner((g[12] ?: g[13])!!.value) }
        }
        cursor = m.range.last + 1
    }
    append(text.substring(cursor))
}

/** One space inside each end only keeps the code's own backticks apart from the delimiters. */
private fun codeSpanText(code: String): String =
    if (code.length > 2 && code.first() == ' ' && code.last() == ' ' && code.isNotBlank()) code.substring(1, code.length - 1) else code

/** What a markdown fragment shows as text, without styling or links: the exact characters [appendInline] puts on screen. */
internal fun inlinePlainText(text: String): String = buildAnnotatedString { appendInline(text, TrefoilLight, 13.sp, Color.Transparent) {} }.text

@Composable
private fun rememberInline(text: String, codeSize: TextUnit = 13.sp, codeBg: Color = Tf.colors.s2): AnnotatedString {
    val c = Tf.colors
    val uri = LocalUriHandler.current
    val files = LocalFileLinks.current
    val threads = LocalThreadLinks.current
    return remember(text, c, codeSize, codeBg, files, threads) { buildAnnotatedString { appendInline(text, c, codeSize, codeBg, files, threads) { runCatching { uri.openUri(it) } } } }
}

/** The texts [MdNodeView] draws for this node through [FindableText], in the order it draws them. */
internal fun MdNode.findBlocks(): List<String> = when (this) {
    is MdNode.Code -> listOf(text)
    is MdNode.Heading -> listOf(inlinePlainText(text))
    is MdNode.Paragraph -> listOf(inlinePlainText(text))
    is MdNode.Quote -> listOf(inlinePlainText(text))
    is MdNode.ListBlock -> items.map { inlinePlainText(it.text) }
    is MdNode.Table -> (header + rows.flatMap { row -> header.indices.map { row[it] } }).map(::inlinePlainText)
    MdNode.Rule, is MdNode.Image -> emptyList()
}

private val MdNode.findBlockCount: Int get() = when (this) {
    is MdNode.ListBlock -> items.size
    is MdNode.Table -> header.size * (rows.size + 1)
    MdNode.Rule, is MdNode.Image -> 0
    else -> 1
}

/** Every text block of a markdown message as Find counts them. */
internal fun markdownFindBlocks(text: String): List<String> = parseMarkdown(text).flatMap { it.findBlocks() }

@Composable
internal fun rememberMarkdownNodes(text: String): List<MdNode> = remember(text) { parseMarkdown(text) }

/** [find] marks the hits of an open Find; null (the usual case) draws the message as it is. */
@Composable
internal fun MarkdownContent(text: String, modifier: Modifier = Modifier, find: ThreadFindEntry? = null, nodes: List<MdNode> = rememberMarkdownNodes(text)) {
    val firstBlocks = if (find == null) null else remember(nodes) { nodes.runningFold(0) { sum, node -> sum + node.findBlockCount } }
    SelectionContainer(modifier) {
        // Keyed by position: while a reply streams the earlier nodes are the same cached instances, so their views skip.
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) { nodes.forEachIndexed { index, node -> key(index) { MdNodeView(node, find, firstBlocks?.get(index) ?: 0) } } }
    }
}

@Composable
private fun MdNodeView(node: MdNode, find: ThreadFindEntry? = null, block: Int = 0) {
    val c = Tf.colors
    val clipboard = LocalClipboardManager.current
    // Wide column: prose-like nodes read at prose width, start-aligned; code and tables keep the whole column (same start edge).
    val layout = LocalConversationLayout.current
    val prose = Modifier.proseWidth(layout)
    when (node) {
        is MdNode.Code -> Surface(shape = RoundedCornerShape(14.dp), color = c.s1, contentColor = c.text, border = BorderStroke(1.dp, c.line)) {
            Column(Modifier.fillMaxWidth()) {
                // Wide pane: a 48dp hit area for Copy (the header row grows by 12dp, the end inset shrinks so the glyph stays put).
                Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = if (layout.wide) 2.dp else 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(node.language.ifBlank { "Code" }, Modifier.weight(1f), style = TrefoilType.mono.copy(fontSize = 11.sp), color = c.muted)
                    TfIconButton(Icons.Default.ContentCopy, "Copy code", { clipboard.setText(AnnotatedString(node.text)) }, Modifier.size(if (layout.wide) 48.dp else 36.dp), iconSize = 15.dp, tint = c.muted)
                }
                val codeScroll = rememberScrollState()
                // Wide pane: a long line fades out at the edge it can still scroll towards.
                FindableText(remember(node.text) { AnnotatedString(node.text) }, Modifier.then(if (layout.wide) Modifier.scrollEdgeFades(codeScroll, c.s1, CodeFadeWidth) else Modifier)
                    .horizontalScroll(codeScroll).padding(start = 14.dp, end = 14.dp, bottom = 12.dp), style = TrefoilType.code, color = c.text, find = find, block = block)
            }
        }
        is MdNode.Heading -> {
            val size = when (node.level) { 1 -> 21; 2 -> 19; 3 -> 17; else -> 15 }
            FindableText(rememberInline(node.text, (size - 2).sp), prose, style = TrefoilType.message.copy(fontSize = size.sp, lineHeight = (size + 7).sp, fontWeight = FontWeight.SemiBold), color = c.text, find = find, block = block)
        }
        is MdNode.Paragraph -> FindableText(rememberInline(node.text), prose, style = TrefoilType.message, color = c.text, find = find, block = block)
        MdNode.Rule -> Box(prose.fillMaxWidth().padding(vertical = 4.dp).height(1.dp).background(c.line))
        is MdNode.Quote -> Row(prose.height(IntrinsicSize.Min)) {
            Box(Modifier.width(3.dp).fillMaxHeight().background(c.line, RoundedCornerShape(2.dp)))
            FindableText(rememberInline(node.text), Modifier.padding(start = 12.dp), style = TrefoilType.message, color = c.muted, find = find, block = block)
        }
        is MdNode.ListBlock -> Column(prose, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            node.items.forEachIndexed { index, item ->
                Row(Modifier.padding(start = (item.depth * 20).dp), verticalAlignment = Alignment.Top) {
                    if (item.checked != null) {
                        Box(Modifier.padding(top = 4.dp, end = 8.dp).size(16.dp).clip(RoundedCornerShape(4.dp))
                            .background(if (item.checked) c.accent else Color.Transparent)
                            .border(1.5.dp, if (item.checked) c.accent else c.muted, RoundedCornerShape(4.dp)), contentAlignment = Alignment.Center) {
                            if (item.checked) Icon(Icons.Default.Check, null, Modifier.size(12.dp), tint = c.onAccent)
                        }
                    } else Text(item.marker, Modifier.widthIn(min = 20.dp).padding(end = 4.dp), style = TrefoilType.message, color = c.muted)
                    FindableText(rememberInline(item.text), Modifier.weight(1f), style = TrefoilType.message, color = if (item.checked == true) c.muted else c.text, find = find, block = block + index)
                }
            }
        }
        is MdNode.Table -> MdTable(node, find, block)
        is MdNode.Image -> MdImage(node, prose)
    }
}

private val MaxInlineImage = 480.dp

/** A host image loads inline through the authenticated loader; anything else (a URL, a relative path, no loader) is a label line. */
@Composable
private fun MdImage(node: MdNode.Image, modifier: Modifier) {
    val c = Tf.colors
    val ui = LocalFileDownloadUi.current
    val path = remember(node.destination) { markdownImageHostPath(node.destination) }
    val documentImages = LocalDocumentImages.current
    val document = remember(node.destination, documentImages) { documentImages?.invoke(node.destination) }
    if (document != null) {
        Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            DocumentImageContent(document, Modifier.widthIn(max = MaxInlineImage)) {
                Text(imageLabelLine(node), style = TrefoilType.message.copy(fontStyle = FontStyle.Italic), color = c.muted)
            }
            if (node.alt.isNotBlank()) Text(node.alt, Modifier.widthIn(max = MaxInlineImage), style = TrefoilType.meta.copy(fontSize = 12.sp), color = c.muted)
        }
    } else if (path != null && drawsImageInline(node, ui.imageLoader != null)) {
        Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val reference = remember(path) { RemoteFileReference(path = path, fileName = path.substringAfterLast('/')) }
            InlineOrCard(reference, Modifier.widthIn(max = MaxInlineImage))
            if (node.alt.isNotBlank()) Text(node.alt, Modifier.widthIn(max = MaxInlineImage), style = TrefoilType.meta.copy(fontSize = 12.sp), color = c.muted)
        }
    } else {
        val uri = LocalUriHandler.current
        val label = remember(node, c) {
            val url = node.destination.trim().removeSurrounding("<", ">")
            buildAnnotatedString {
                append(IMAGE_LABEL_PREFIX)
                val text = imageLabel(node.alt, node.destination)
                if (isSafeLink(url)) appendLink(url, c, { runCatching { uri.openUri(it) } }) { append(text) } else append(text)
            }
        }
        Text(label, modifier, style = TrefoilType.message.copy(fontStyle = FontStyle.Italic), color = c.muted)
    }
}

private val TableMinColumn = 64.dp
private val TableMaxColumn = 280.dp
private val TableMaxColumnWide = 520.dp
private const val TableMaxColumnWideFraction = .65f
private val CodeFadeWidth = 24.dp

/**
 * Widest a single table column may get, in px. Phone panes keep [TableMaxColumn]; a wide pane lets one column grow to
 * min([TableMaxColumnWide], 65% of the width the table has) so a long unbroken token is not split mid-word.
 * Many columns still shrink or scroll through [tableColumnWidths]; only this per-column cap moves.
 */
internal fun tableMaxColumnPx(wide: Boolean, availablePx: Int, density: Float): Int {
    val narrow = (TableMaxColumn.value * density).roundToInt()
    if (!wide || availablePx == Constraints.Infinity) return narrow
    return minOf((TableMaxColumnWide.value * density).roundToInt(), (availablePx * TableMaxColumnWideFraction).toInt())
}

/**
 * Draws a [width]-wide fade to [color] at each end of the scrolling viewport that can still scroll towards that end.
 * Apply it OUTSIDE the scrolling modifier so the fade sits on the viewport edge, not on the scrolled content.
 */
internal fun Modifier.scrollEdgeFades(state: ScrollState, color: Color, width: Dp): Modifier = drawWithContent {
    drawContent()
    val w = width.toPx().coerceAtMost(size.width / 2f)
    if (state.canScrollBackward) drawRect(Brush.horizontalGradient(listOf(color, Color.Transparent), startX = 0f, endX = w), size = Size(w, size.height))
    if (state.canScrollForward) drawRect(Brush.horizontalGradient(listOf(Color.Transparent, color), startX = size.width - w, endX = size.width), topLeft = Offset(size.width - w, 0f), size = Size(w, size.height))
}

@Composable
private fun MdTable(table: MdNode.Table, find: ThreadFindEntry? = null, block: Int = 0) {
    val c = Tf.colors
    val cols = table.header.size
    val shape = RoundedCornerShape(10.dp)
    val cellStyle = TrefoilType.message.copy(fontSize = 13.5.sp, lineHeight = 19.sp)
    val rowCount = table.rows.size + 1
    val wide = LocalConversationLayout.current.wide
    BoxWithConstraints {
    val available = constraints.maxWidth
    Box(Modifier.clip(shape).border(1.dp, c.line, shape).horizontalScroll(rememberScrollState())) {
        Layout(content = {
            for (r in 0 until rowCount) for (col in 0 until cols) {
                val header = r == 0
                val raw = if (header) table.header[col] else table.rows[r - 1][col]
                val align = table.align.getOrElse(col) { MdAlign.Start }
                val lastCol = col == cols - 1
                val lastRow = r == rowCount - 1
                Box(Modifier.fillMaxSize().background(if (header) c.s2 else Color.Transparent).drawBehind {
                    val t = 1.dp.toPx()
                    if (!lastCol) drawRect(c.line, Offset(size.width - t, 0f), Size(t, size.height))
                    if (!lastRow) drawRect(c.line, Offset(0f, size.height - t), Size(size.width, t))
                }.padding(horizontal = 10.dp, vertical = 8.dp)) {
                    FindableText(rememberInline(raw, 12.5.sp, if (header) c.s3 else c.s2), Modifier.fillMaxWidth(),
                        style = cellStyle.copy(fontWeight = if (header) FontWeight.SemiBold else cellStyle.fontWeight,
                            textAlign = when (align) { MdAlign.Start -> TextAlign.Start; MdAlign.Center -> TextAlign.Center; MdAlign.End -> TextAlign.End }),
                        color = c.text, find = find, block = block + r * cols + col)
                }
            }
        }) { measurables, _ ->
            val minW = TableMinColumn.roundToPx(); val maxW = tableMaxColumnPx(wide, available, density).coerceAtLeast(minW)
            val natural = IntArray(cols) { col ->
                (0 until rowCount).maxOf { r -> measurables[r * cols + col].maxIntrinsicWidth(Int.MAX_VALUE) }.coerceIn(minW, maxW)
            }
            // Longest unbreakable word per column: below this a cell can't wrap any narrower.
            val tightest = IntArray(cols) { col ->
                (0 until rowCount).maxOf { r -> measurables[r * cols + col].minIntrinsicWidth(Int.MAX_VALUE) }.coerceIn(minW, natural[col])
            }
            val widths = tableColumnWidths(natural, tightest, available)
            val heights = IntArray(rowCount) { r -> (0 until cols).maxOf { col -> measurables[r * cols + col].maxIntrinsicHeight(widths[col]) } }
            val placeables = measurables.mapIndexed { index, m -> m.measure(Constraints.fixed(widths[index % cols], heights[index / cols])) }
            layout(widths.sum(), heights.sum()) {
                var y = 0
                for (r in 0 until rowCount) {
                    var x = 0
                    for (col in 0 until cols) { placeables[r * cols + col].placeRelative(x, y); x += widths[col] }
                    y += heights[r]
                }
            }
        }
    }
    }
}

/**
 * Auto table layout: natural widths when they fit; otherwise columns give up their slack in proportion,
 * wrapping text, down to their longest word. Only a table that can't fit even then scrolls sideways.
 */
internal fun tableColumnWidths(natural: IntArray, tightest: IntArray, available: Int): IntArray {
    val naturalSum = natural.sum(); val tightSum = tightest.sum()
    if (available == Constraints.Infinity || naturalSum <= available) return natural
    if (tightSum >= available) return tightest
    val ratio = (available - tightSum).toDouble() / (naturalSum - tightSum)
    val widths = IntArray(natural.size) { tightest[it] + ((natural[it] - tightest[it]) * ratio).toInt() }
    widths[widths.indices.maxBy { natural[it] - tightest[it] }] += available - widths.sum()
    return widths
}
