package com.tajchert.trefoil.ui

import androidx.compose.foundation.layout.Box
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
    val starts = remember(entryId, text, find.query, find.ranges) { threadFindStarts(blocks(text), find.query, find.ranges) }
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

/** Runs [place] once for [navigation], after the conversation has brought the row on screen. */
@Composable
private fun PlaceThreadFindHit(navigation: Int, reveal: ThreadFindReveal, place: suspend () -> Unit) {
    val arrived = reveal.arrivedAt == navigation
    LaunchedEffect(navigation, arrived) {
        if (!arrived || !reveal.claim(navigation)) return@LaunchedEffect
        withFrameNanos { }
        reveal.scroll(place)
    }
}

/** A target for a hit in [entryId] whose words this row does not draw or could not match: the row's top comes into view. */
@Composable
internal fun ThreadFindAnchor(entryId: String, entry: ThreadFindEntry?) {
    val find = LocalThreadFindHighlight.current ?: return
    if (find.active?.entryId != entryId || entry?.placesHit == true) return
    val requester = remember { BringIntoViewRequester() }
    val margin = with(LocalDensity.current) { HitMargin.toPx() }
    Box(Modifier.bringIntoViewRequester(requester))
    PlaceThreadFindHit(find.navigation, find.reveal) { requester.bringIntoView(Rect(0f, -margin / 2, 1f, margin * 1.5f)) }
}
