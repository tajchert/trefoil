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
 * when only the selection moved (a handle drag, a tap, an arrow key) it also shows the line beyond it, so a handle held at the
 * top or bottom edge keeps revealing hidden lines as it moves.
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
    field.maxHeight = linesHeight + verticalPadding
    val current by rememberUpdatedState(value)
    LaunchedEffect(field) {
        var shown: TextFieldValue? = null
        snapshotFlow { Triple(current, field.layout, scroll.viewportSize) }.collect { (now, layout, viewport) ->
            // Wait for the layout of this text and a measured viewport; a value already shown is left alone, so a drag scroll sticks.
            if (layout == null || viewport == 0 || layout.layoutInput.text.text != now.text) return@collect
            val before = shown
            if (before != null && before.text == now.text && before.selection == now.selection) return@collect
            shown = now
            val (top, bottom) = caretSpan(layout, now, before, field.textTop(), scroll.maxValue + viewport)
            val target = scrollToShow(scroll.value, viewport, top, bottom)
            // Scroll even when already there: that also stops a bring-into-view still animating to the caret from before this value
            // (focusing asks for the caret as it was before the tap that focused). A drag in progress outranks this; skip it then.
            try { scroll.scrollTo(target) } catch (e: CancellationException) { currentCoroutineContext().ensureActive() }
        }
    }
    return field
}

/**
 * The top and bottom, in content coordinates (the text starts [textTop] down content [contentHeight] high), of what shows the
 * moving end of [now]'s selection: the start when only the start changed since [before], else the end. With the text unchanged
 * (only the selection moved) one line beyond it on each side is included. The first and last lines reach the content's own edges
 * (the padding around the text).
 */
internal fun caretSpan(layout: TextLayoutResult, now: TextFieldValue, before: TextFieldValue?, textTop: Float, contentHeight: Int): Pair<Float, Float> {
    val selection = now.selection
    val moving = if (before != null && selection.start != before.selection.start && selection.end == before.selection.end) selection.start else selection.end
    val line = layout.getLineForOffset(moving.coerceIn(0, now.text.length))
    val context = if (before != null && before.text == now.text) 1 else 0
    val last = layout.lineCount - 1
    val first = (line - context).coerceAtLeast(0)
    val end = (line + context).coerceAtMost(last)
    val top = if (first == 0) 0f else textTop + layout.getLineTop(first)
    val bottom = if (end == last) contentHeight.toFloat() else textTop + layout.getLineBottom(end)
    return top to bottom
}

/** The scroll position nearest [scroll] at which a [viewport]-high window shows [top]..[bottom]; the top wins when both cannot show. */
internal fun scrollToShow(scroll: Int, viewport: Int, top: Float, bottom: Float): Int = when {
    top < scroll -> top.roundToInt()
    bottom > scroll + viewport -> maxOf((bottom - viewport).roundToInt(), 0).let { if (it > top) top.roundToInt() else it }
    else -> scroll
}
