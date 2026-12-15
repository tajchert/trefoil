package com.tajchert.trefoil.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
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
 * selection to the edge of the visible lines (as a dragged handle does) reveals the hidden line beyond it.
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
                onSetModelOption = { _, _ -> }, stop = {}, onSend = {}, onCancelQueued = {}, onSteerQueued = {}, onResumeQueue = {})
        }
    }

    private val field get() = compose.onNode(hasSetTextAction())

    /** 1-based line of the caret. */
    private fun caretLine(): Int {
        val caret = field.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange].start
        return text.substring(0, caret).count { it == '\n' } + 1
    }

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

    @Test fun movingTheSelectionToTheTopEdgeRevealsTheLineAbove() {
        show()
        // The last lines show; a handle dragged onto the top visible line brings the line above it into view, and so on upward.
        val topLine = lineAt(top = true)
        field.performTextInputSelection(TextRange(long.indexOf("line $topLine\n")))
        idle()
        assertEquals(topLine - 1, lineAt(top = true))
    }

    @Test fun movingTheSelectionToTheBottomEdgeRevealsTheLineBelow() {
        show()
        drag(down = true)
        // The first lines show; a selection end dragged onto the bottom visible line brings the line below it into view.
        val bottomLine = lineAt(top = false)
        field.performTextInputSelection(TextRange(0, long.indexOf("line $bottomLine\n")))
        idle()
        assertEquals(bottomLine + 1, lineAt(top = false))
    }

    @Test fun scrollTargetKeepsARangeInViewAndPrefersItsTop() {
        assertEquals(50, scrollToShow(scroll = 50, viewport = 100, top = 60f, bottom = 120f))
        assertEquals(20, scrollToShow(scroll = 50, viewport = 100, top = 20f, bottom = 60f))
        assertEquals(100, scrollToShow(scroll = 50, viewport = 100, top = 120f, bottom = 200f))
        assertEquals(120, scrollToShow(scroll = 0, viewport = 100, top = 120f, bottom = 400f))
    }
}

/** Robolectric has no surface for the platform magnifier a text drag opens; dismissing it would throw. */
@Implements(android.widget.Magnifier::class)
class NoOpMagnifier {
    @Implementation fun show(sourceCenterX: Float, sourceCenterY: Float, magnifierCenterX: Float, magnifierCenterY: Float) {}
    @Implementation fun update() {}
    @Implementation fun dismiss() {}
}
