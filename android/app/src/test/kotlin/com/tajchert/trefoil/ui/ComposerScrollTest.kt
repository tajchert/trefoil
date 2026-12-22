package com.tajchert.trefoil.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.text.TextRange
import com.tajchert.trefoil.core.model.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/**
 * A draft longer than the composer's six visible lines: a vertical drag inside the field scrolls its text, and moving the
 * end of a selection to the edge of the visible lines (as a dragged handle does) reveals the hidden line beyond it, while a tap
 * on an edge line does not scroll.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h800dp", shadows = [NoOpMagnifier::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ComposerScrollTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val environment = SavedEnvironment("env", "Fixture", "https://fixture.invalid", "fixture-token")
    private val state = ClientState(environment = environment, selectedThreadId = "t", canWrite = true, connection = ConnectionStatus.Connected,
        threads = listOf(ThreadSummary("t", "p", "Thread")))
    private val long = (1..20).joinToString("\n") { "line $it" }
    private var text by mutableStateOf(long)

    private fun show() = compose.setContent {
        TrefoilTheme {
            ConversationComposer(state, null, text, { text = it }, waiting = false, stopPending = false, onSetRuntimeMode = {}, onSetModel = {},
                onSetModelOption = { _, _ -> }, stop = {}, onSend = {}, onCancelQueued = {}, onSteerQueued = {}, onResumeQueue = { _, _ -> })
        }
    }

    private val field get() = compose.onNode(hasSetTextAction())

    /** 1-based line of the caret. */
    private fun caretLine(): Int {
        val caret = field.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange].start
        return text.substring(0, caret).count { it == '\n' } + 1
    }

    /** 1-based lines at least half visible, read from the scroll range (the verticalScroll in its modifier chain merges into its node) without touching the field. */
    private fun visibleLines(): IntRange {
        val node = field.fetchSemanticsNode()
        val layout = mutableListOf<TextLayoutResult>().also { node.config[SemanticsActions.GetTextLayoutResult].action!!(it) }.single()
        // The scrolled content is the text plus the composer's padding, 14dp above it and 2dp below; the viewport is what of it
        // the scroll range leaves.
        val range = node.config[SemanticsProperties.VerticalScrollAxisRange]
        val dp = node.layoutInfo.density.density
        val top = range.value() - 14f * dp
        val bottom = top + (16f * dp + layout.size.height - range.maxValue())
        val lines = (0 until layout.lineCount).filter { minOf(layout.getLineBottom(it), bottom) - maxOf(layout.getLineTop(it), top) >= (layout.getLineBottom(it) - layout.getLineTop(it)) / 2 }
        return lines.first() + 1..lines.last() + 1
    }

    private fun offsetOf(line: Int) = long.indexOf("line $line\n")

    /** Taps the field just inside its top (or bottom) edge and returns the line the caret landed on. */
    private fun lineAt(top: Boolean): Int {
        idle()
        field.performTouchInput { click(Offset(centerX, if (top) this.top + 4f * density else bottom - 4f * density)) }
        idle()
        return caretLine()
    }

    /** Waits out the double-tap window, so one gesture never pairs with the previous one into a double-tap selection. */
    private fun idle() { compose.mainClock.advanceTimeBy(1_000); compose.waitForIdle() }

    /** One drag well past the field's height, so it reaches the end it heads for. */
    private fun drag(down: Boolean) {
        idle()
        field.performTouchInput { if (down) swipeDown(top + 4f * density, bottom + 800f * density, 600) else swipeUp(bottom - 4f * density, top - 800f * density, 600) }
        idle()
    }

    @Test fun startsScrolledToTheCaretAtTheEnd() {
        show()
        assertEquals(20, lineAt(top = false))
    }

    @Test fun dragDownRevealsTheFirstLinesAndDragUpTheLast() {
        show()
        drag(down = true)
        assertEquals(1, lineAt(top = true))
        // The tap focused the field; focusing must not scroll back to where the caret was before the tap.
        assertEquals(1, lineAt(top = true))
        drag(down = false)
        assertEquals(20, lineAt(top = false))
    }

    @Test fun aTapOnAnEdgeLineDoesNotScroll() {
        show()
        drag(down = true)
        val shown = visibleLines()
        assertEquals(shown.last, lineAt(top = false))
        assertEquals(shown, visibleLines())
        assertEquals(shown.first, lineAt(top = true))
        assertEquals(shown, visibleLines())
    }

    @Test fun movingTheSelectionToTheTopEdgeRevealsTheLineAbove() {
        show()
        field.performTouchInput { click(center) }
        idle()
        // The last lines show; a selection anchored at the end, its handle dragged onto the top visible line, brings the line above it into view.
        val shown = visibleLines()
        assertEquals(20, shown.last)
        field.performTextInputSelection(TextRange(long.length, offsetOf(shown.last - 1)))
        idle()
        assertEquals(shown, visibleLines())
        field.performTextInputSelection(TextRange(long.length, offsetOf(shown.first)))
        idle()
        assertEquals(shown.first - 1, visibleLines().first)
    }

    @Test fun movingTheSelectionToTheBottomEdgeRevealsTheLineBelow() {
        show()
        drag(down = true)
        // The first lines show; a selection end dragged onto the bottom visible line brings the line below it into view.
        val shown = visibleLines()
        assertEquals(1, shown.first)
        // Selection handles only exist on a focused field; focus it with a tap that does not scroll.
        field.performTouchInput { click(center) }
        idle()
        assertEquals(shown, visibleLines())
        field.performTextInputSelection(TextRange(0, offsetOf(2)))
        idle()
        assertEquals(shown, visibleLines())
        field.performTextInputSelection(TextRange(0, offsetOf(shown.last)))
        idle()
        assertEquals(shown.last + 1, visibleLines().last)
    }

    @Test fun scrollTargetKeepsARangeInViewAndPrefersItsTop() {
        assertEquals(50, scrollToShow(scroll = 50, viewport = 100, top = 60f, bottom = 120f))
        assertEquals(20, scrollToShow(scroll = 50, viewport = 100, top = 20f, bottom = 60f))
        assertEquals(100, scrollToShow(scroll = 50, viewport = 100, top = 120f, bottom = 200f))
        // A span taller than the viewport shows its top, or its bottom when the selection moved down.
        assertEquals(120, scrollToShow(scroll = 0, viewport = 100, top = 120f, bottom = 400f))
        assertEquals(300, scrollToShow(scroll = 0, viewport = 100, top = 120f, bottom = 400f, preferBottom = true))
    }
}

/** Robolectric has no surface for the platform magnifier a text drag opens; dismissing it would throw. */
@Implements(android.widget.Magnifier::class)
class NoOpMagnifier {
    @Implementation fun show(sourceCenterX: Float, sourceCenterY: Float, magnifierCenterX: Float, magnifierCenterY: Float) {}
    @Implementation fun update() {}
    @Implementation fun dismiss() {}
}
