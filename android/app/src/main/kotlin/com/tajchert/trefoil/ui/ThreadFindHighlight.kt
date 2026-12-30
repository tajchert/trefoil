package com.tajchert.trefoil.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import com.tajchert.trefoil.core.model.ThreadFindMatch
import com.tajchert.trefoil.core.model.threadFindRanges
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import java.util.IdentityHashMap

/** Finds the hits of a query in one rendered text block; replaced in tests and previews. */
internal val LocalThreadFindRanges = staticCompositionLocalOf<(String, String) -> List<IntRange>> { ::threadFindRanges }

/** What the rows of a conversation with an open Find mark. Null while Find is closed, so rows do no work then. */
@Immutable
internal class ThreadFindHighlight(val query: String, val ranges: (String, String) -> List<IntRange>, val active: ThreadFindMatch?, val navigation: Int, val reveal: ThreadFindReveal)

internal val LocalThreadFindHighlight = compositionLocalOf<ThreadFindHighlight?> { null }

/** Marks for one message: [starts] is the number of hits before each of its text blocks, then the total. */
@Immutable
internal class ThreadFindEntry(
    val query: String, val ranges: (String, String) -> List<IntRange>, private val starts: IntArray, private val occurrence: Int?,
    val navigation: Int, val reveal: ThreadFindReveal,
) {
    /** The current hit is one of the hits found here. The server may count differently; then the row itself is the target. */
    val placesHit: Boolean = occurrence != null && occurrence in 0 until starts.last()

    /** Which of block [block]'s own hits is the current one, or null. */
    fun activeIn(block: Int): Int? {
        if (!placesHit || block !in 0 until starts.size - 1) return null
        return (occurrence!! - starts[block]).takeIf { it >= 0 && occurrence < starts[block + 1] }
    }
}

/** Numbers the hits across [blocks] in order: the count before each block, then the total. */
internal fun threadFindStarts(blocks: List<String>, query: String, ranges: (String, String) -> List<IntRange>): IntArray {
    val starts = IntArray(blocks.size + 1)
    blocks.forEachIndexed { index, text -> starts[index + 1] = starts[index] + ranges(text, query).size }
    return starts
}

/** [blocks] are the texts the row draws, in order, one per [FindableText]. */
@Composable
internal fun rememberThreadFindEntry(entryId: String, text: String, blocks: (String) -> List<String>): ThreadFindEntry? {
    val find = LocalThreadFindHighlight.current ?: return null
    return rememberThreadFindEntry(find, entryId, remember(entryId, text, find.query, find.ranges) { threadFindStarts(blocks(text), find.query, find.ranges) })
}

/** The same for the markdown [nodes] the row draws: while a reply streams only its changed nodes are counted again. */
@Composable
internal fun rememberThreadFindEntry(entryId: String, nodes: List<MdNode>): ThreadFindEntry? {
    val find = LocalThreadFindHighlight.current ?: return null
    val counts = remember(entryId) { MarkdownFindCounts() }
    return rememberThreadFindEntry(find, entryId, remember(counts, nodes, find.query, find.ranges) { counts.starts(nodes, find.query, find.ranges) })
}

/** [threadFindStarts] over markdown nodes, which the parser shares between versions of a growing text. */
internal class MarkdownFindCounts {
    private class Counted(val blocks: List<String>) { var counts = IntArray(0) }
    private var nodes = IdentityHashMap<MdNode, Counted>()
    private var query: String? = null
    private var ranges: ((String, String) -> List<IntRange>)? = null
    private var last = IntArray(1)

    /** The last array again when nothing in it changed, so the row keeps its [ThreadFindEntry]. */
    fun starts(drawn: List<MdNode>, query: String, ranges: (String, String) -> List<IntRange>): IntArray {
        val recount = query != this.query || ranges !== this.ranges
        this.query = query; this.ranges = ranges
        val kept = IdentityHashMap<MdNode, Counted>(drawn.size * 2)
        val starts = ArrayList<Int>().apply { add(0) }
        for (node in drawn) {
            val known = kept[node] ?: nodes[node]?.also { if (recount) it.counts = it.blocks.hits(query, ranges) }
                ?: Counted(node.findBlocks()).also { it.counts = it.blocks.hits(query, ranges) }
            kept[node] = known
            known.counts.forEach { starts += starts.last() + it }
        }
        nodes = kept
        return starts.toIntArray().let { if (it.contentEquals(last)) last else it.also { last = it } }
    }

    private fun List<String>.hits(query: String, ranges: (String, String) -> List<IntRange>) = IntArray(size) { ranges(this[it], query).size }
}

@Composable
private fun rememberThreadFindEntry(find: ThreadFindHighlight, entryId: String, starts: IntArray): ThreadFindEntry {
    val occurrence = find.active?.takeIf { it.entryId == entryId }?.occurrence
    // Rows without the current hit keep their instance through a step, so they do not redraw.
    return remember(starts, occurrence, if (occurrence != null) find.navigation else 0) { ThreadFindEntry(find.query, find.ranges, starts, occurrence, find.navigation, find.reveal) }
}

internal fun AnnotatedString.withFindMarks(ranges: List<IntRange>, active: Int?, mark: Color, activeMark: Color): AnnotatedString {
    if (ranges.isEmpty()) return this
    return AnnotatedString.Builder(this).apply {
        ranges.forEachIndexed { index, range ->
            val start = range.first.coerceIn(0, length)
            val end = (range.last + 1).coerceIn(start, length)
            if (end > start) addStyle(SpanStyle(background = if (index == active) activeMark else mark), start, end)
        }
    }.toAnnotatedString()
}

private val HitMargin = 72.dp
private val HitSideMargin = 24.dp

/** A text block of a message, number [block] of its row. Without [find] it is a plain [Text]. */
@Composable
internal fun FindableText(text: AnnotatedString, modifier: Modifier = Modifier, style: TextStyle, color: Color = Color.Unspecified, find: ThreadFindEntry? = null, block: Int = 0) {
    if (find == null) { Text(text, modifier, style = style, color = color); return }
    val c = Tf.colors
    val ranges = remember(text.text, find.query, find.ranges) { find.ranges(text.text, find.query) }
    val active = find.activeIn(block)?.takeIf { it in ranges.indices }
    val mark = c.amber.copy(alpha = if (c.isDark) .24f else .18f)
    val activeMark = c.amber.copy(alpha = if (c.isDark) .58f else .42f)
    val marked = remember(text, ranges, active, mark, activeMark) { text.withFindMarks(ranges, active, mark, activeMark) }
    val requester = remember { BringIntoViewRequester() }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    Text(marked, modifier.bringIntoViewRequester(requester), style = style, color = color, onTextLayout = { layout = it })
    if (active != null) {
        val margin = with(LocalDensity.current) { HitMargin.toPx() }
        val side = with(LocalDensity.current) { HitSideMargin.toPx() }
        PlaceThreadFindHit(find.navigation, find.reveal) {
            val result = snapshotFlow { layout }.filterNotNull().first()
            val hit = hitBounds(result, ranges[active])
            requester.bringIntoView(Rect(hit.left - side, hit.top - margin, hit.right + side, hit.bottom + margin))
        }
    }
}

/** The hit's box on its first line. */
private fun hitBounds(layout: TextLayoutResult, range: IntRange): Rect {
    val last = layout.layoutInput.text.length - 1
    if (last < 0) return Rect.Zero
    val start = layout.getBoundingBox(range.first.coerceIn(0, last))
    val end = layout.getBoundingBox(range.last.coerceIn(0, last))
    return if (end.top == start.top) Rect(minOf(start.left, end.left), start.top, maxOf(start.right, end.right), start.bottom) else start
}

/** Runs [place] once for [navigation], after the conversation has brought the row on screen; a [fallback] lets the words themselves go first. */
@Composable
private fun PlaceThreadFindHit(navigation: Int, reveal: ThreadFindReveal, fallback: Boolean = false, place: suspend () -> Unit) {
    val arrived = reveal.arrivedAt == navigation
    LaunchedEffect(navigation, arrived, fallback) {
        if (!arrived) return@LaunchedEffect
        // A fold that opens for the hit draws its words in the frame after this row's own.
        if (fallback) repeat(2) { withFrameNanos { } }
        if (!reveal.claim(navigation)) return@LaunchedEffect
        withFrameNanos { }
        reveal.scroll(place)
    }
}

/** The target for a hit in [entryId] whose words this row does not draw, or whose words none of its blocks took: the row's top comes into view. */
@Composable
internal fun ThreadFindAnchor(entryId: String, entry: ThreadFindEntry?) {
    val find = LocalThreadFindHighlight.current ?: return
    if (find.active?.entryId != entryId) return
    val requester = remember { BringIntoViewRequester() }
    val margin = with(LocalDensity.current) { HitMargin.toPx() }
    // Takes no room, but the target itself needs a size: the list scrolls far past an empty one.
    Box(Modifier.size(0.dp)) { Box(Modifier.requiredSize(1.dp).bringIntoViewRequester(requester)) }
    PlaceThreadFindHit(find.navigation, find.reveal, fallback = entry?.placesHit == true) { requester.bringIntoView(Rect(0f, -margin / 2, 1f, margin * 1.5f)) }
}
