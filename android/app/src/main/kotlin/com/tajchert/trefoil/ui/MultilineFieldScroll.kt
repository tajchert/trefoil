package com.tajchert.trefoil.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.math.roundToInt

/**
 * Scrolling for a multi-line `BasicTextField(TextFieldValue)` taller than its line cap.
 *
 * The legacy text field's own `maxLines` scrolling does not follow a vertical drag on foundation 1.13 (the drag never scrolls its
 * text, so lines above or below the visible ones cannot be reached), and a dragged selection handle stops at the first or last
 * visible line. So the field gets no `maxLines`: it lays out every line inside [modifier], a [verticalScroll] viewport capped at
 * the line limit, which a drag scrolls. [rememberMultilineFieldScroll] keeps the caret, or the selection end that moved, in view;
 * when one end of an existing selection moved (a dragged selection handle, or a long-press selection being extended) it also
 * shows the line beyond it, so a handle moved onto the top or bottom edge reveals the hidden line past it. A plain caret (a tap,
 * an arrow key, a dragged caret handle) gets no look-ahead, so a tap on an edge line never scrolls under the finger; a dragged
 * caret handle stops at the visible edge, and a drag on the text scrolls further. While the field is empty it is not capped, so
 * a long placeholder shows whole.
 *
 * The field asks to bring its caret into view when it gains focus, with the caret from before the tap that focused it (a tap on
 * line 1 of a field scrolled to the top would animate to the old caret at the end); the scroll to the new caret stops that.
 *
 * Wiring: put [modifier] on the field where the scrolling area starts (around the padding that should scroll with the text),
 * pass [onTextLayout] to the field, and wrap the decoration box's inner text field in [textModifier].
 */
@Stable
internal class MultilineFieldScroll(internal val scroll: ScrollState) {
    internal var layout: TextLayoutResult? by mutableStateOf(null)
    internal var content: LayoutCoordinates? = null
    internal var text: LayoutCoordinates? = null
    internal var maxHeight: Dp = Dp.Unspecified
    val onTextLayout: (TextLayoutResult) -> Unit = { layout = it }
    val modifier: Modifier get() = Modifier.heightIn(max = maxHeight).verticalScroll(scroll).onPlaced { content = it }
    val textModifier: Modifier = Modifier.onPlaced { text = it }

    /** How far down the scrolled content the text starts (the padding above it). */
    internal fun textTop(): Float =
        content?.let { content -> text?.takeIf { it.isAttached && content.isAttached }?.let { content.localPositionOf(it, Offset.Zero).y } } ?: 0f
}

/**
 * [maxLines] lines of [textStyle] plus [verticalPadding] (the padding inside [MultilineFieldScroll.modifier]) is the most the
 * field grows to; [value] is the field's value, followed so its caret stays visible.
 */
@Composable
internal fun rememberMultilineFieldScroll(value: TextFieldValue, maxLines: Int, textStyle: TextStyle, verticalPadding: Dp = 0.dp): MultilineFieldScroll {
    val scroll = rememberScrollState()
    val field = remember(scroll) { MultilineFieldScroll(scroll) }
    val measurer = rememberTextMeasurer(cacheSize = 1)
    val density = LocalDensity.current
    // The same measure the legacy field's maxLines uses: the height of maxLines empty lines in the field's style.
    val linesHeight = remember(maxLines, textStyle, density) {
        with(density) { measurer.measure("\n".repeat((maxLines - 1).coerceAtLeast(0)), textStyle).size.height.toDp() }
    }
    // Empty, only a placeholder shows: let it grow to its full height. The cap stays finite, since a verticalScroll inside a
    // scrolling parent may not be measured without a height limit.
    field.maxHeight = if (value.text.isEmpty()) maxOf(linesHeight + verticalPadding, 1_000.dp) else linesHeight + verticalPadding
    val current by rememberUpdatedState(value)
    LaunchedEffect(field) {
        var shown: TextFieldValue? = null
        var shownViewport = 0
        snapshotFlow { Triple(current, field.layout, scroll.viewportSize) }.collect { (now, layout, viewport) ->
            // Wait for the layout of this text and a measured viewport. A value already shown is left alone, so a drag scroll sticks,
            // unless the viewport shrank (a window resized to fewer lines): then the caret is brought back into view.
            if (layout == null || viewport == 0 || layout.layoutInput.text.text != now.text) return@collect
            val shrank = viewport < shownViewport
            shownViewport = viewport
            val before = shown
            val unchanged = before != null && before.text == now.text && before.selection == now.selection
            if (unchanged && !shrank) return@collect
            shown = now
            val span = caretSpan(layout, now, before.takeUnless { unchanged }, field.textTop(), scroll.maxValue + viewport)
            val target = scrollToShow(scroll.value, viewport, span.top, span.bottom, span.preferBottom)
            // Scroll even when already there: that also stops a bring-into-view still animating to the caret from before this value
            // (focusing asks for the caret as it was before the tap that focused). A drag in progress outranks this; skip it then.
            try { scroll.scrollTo(target) } catch (e: CancellationException) { currentCoroutineContext().ensureActive() }
        }
    }
    return field
}

/** What to keep in view, in content coordinates; [preferBottom] says which end wins when the viewport cannot show both. */
internal data class CaretSpan(val top: Float, val bottom: Float, val preferBottom: Boolean)

/**
 * The span, in content coordinates (the text starts [textTop] down content [contentHeight] high), that shows the moving end of
 * [now]'s selection: the start when only the start changed since [before], else the end. When [before] was already a selection
 * over the same text and [now] still is one (a selection end being dragged), one line beyond the moving end on each side is
 * included, and the side it moved toward wins when the viewport cannot show all of it. The first and last lines reach the
 * content's own edges (the padding around the text).
 */
internal fun caretSpan(layout: TextLayoutResult, now: TextFieldValue, before: TextFieldValue?, textTop: Float, contentHeight: Int): CaretSpan {
    val selection = now.selection
    val startMoved = before != null && selection.start != before.selection.start && selection.end == before.selection.end
    val moving = if (startMoved) selection.start else selection.end
    val line = layout.getLineForOffset(moving.coerceIn(0, now.text.length))
    val extending = before != null && before.text == now.text && !before.selection.collapsed && !selection.collapsed
    val context = if (extending) 1 else 0
    val last = layout.lineCount - 1
    val first = (line - context).coerceAtLeast(0)
    val end = (line + context).coerceAtMost(last)
    val top = if (first == 0) 0f else textTop + layout.getLineTop(first)
    val bottom = if (end == last) contentHeight.toFloat() else textTop + layout.getLineBottom(end)
    val was = before?.selection?.let { if (startMoved) it.start else it.end }
    return CaretSpan(top, bottom, preferBottom = was != null && moving > was)
}

/**
 * The scroll position nearest [scroll] at which a [viewport]-high window shows [top]..[bottom]. When both cannot show, the top
 * wins, or the bottom with [preferBottom].
 */
internal fun scrollToShow(scroll: Int, viewport: Int, top: Float, bottom: Float, preferBottom: Boolean = false): Int {
    val toBottom = maxOf((bottom - viewport).roundToInt(), 0)
    return when {
        bottom - top > viewport -> if (preferBottom) toBottom else top.roundToInt()
        top < scroll -> top.roundToInt()
        bottom > scroll + viewport -> toBottom
        else -> scroll
    }
}
