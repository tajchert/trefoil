package com.tajchert.trefoil.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tajchert.trefoil.core.model.ClientState
import com.tajchert.trefoil.core.model.ConnectionStatus
import com.tajchert.trefoil.core.model.ProviderInstance
import com.tajchert.trefoil.core.model.ProviderUsageLimits
import com.tajchert.trefoil.core.model.SavedEnvironment
import com.tajchert.trefoil.core.model.UsageLimitWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Drag and drop reorder of the provider limit cards, driven by touch events on a device. */
@RunWith(AndroidJUnit4::class)
class UsageLimitDragTest {
    @get:Rule val compose = createComposeRule()

    private var order by mutableStateOf(emptyList<String>())
    private val saved = mutableListOf<List<String>>()

    // Three providers with limits, of three different card heights.
    private val providers = listOf(
        ProviderInstance("claude", "claudeAgent", "Claude", usageLimits = limits(window("5h", 62.0), window("Weekly", 41.0))),
        ProviderInstance("codex", "codex", "Codex", usageLimits = limits(window("Weekly", 20.0))),
        ProviderInstance("cursor", "cursor", "Grok Build", usageLimits = ProviderUsageLimits(CHECKED, unavailableReason = "unsupported")),
    )

    private fun limits(vararg windows: UsageLimitWindow) = ProviderUsageLimits(CHECKED, windows.toList())

    private fun window(label: String, used: Double) = UsageLimitWindow(label, label, label, used)

    private fun show(height: Dp? = null) {
        val state = ClientState(
            environment = SavedEnvironment("m", "Mac mini", "https://fixture.example", "fixture"),
            connection = ConnectionStatus.Connected, providers = providers, canReadUsage = true,
        )
        compose.setContent {
            TrefoilTheme {
                Box(if (height == null) Modifier.fillMaxSize() else Modifier.fillMaxWidth().height(height)) {
                    UsageScreen(state, UsageUiState(), {}, {}, {}, {}, limitOrder = order, onLimitOrderChange = { saved += it; order = it })
                }
            }
        }
        compose.waitForIdle()
    }

    private fun card(name: String) = compose.onNode(hasTestTag("usage-limit-card") and hasAnyDescendant(hasText(name)))

    private fun handle(name: String) = compose.onNodeWithContentDescription("Reorder $name")

    /** Top of the card in root pixels, also when it is scrolled partly out of the list. */
    private fun top(name: String) = card(name).fetchSemanticsNode().positionInRoot.y

    private fun centerY(name: String) = top(name) + card(name).fetchSemanticsNode().size.height / 2f

    /**
     * Finger down, a hold for a long press, 20 moves a frame apart, up.
     * The test clock is stepped by hand: a held card runs a per-frame edge scroll loop, so Compose is never idle until
     * the release. The waitForIdle at the end then also proves that the release stopped that loop.
     */
    private fun SemanticsNodeInteraction.drag(dy: Float, longPress: Boolean = false) {
        var timeout = 0L
        performTouchInput { timeout = viewConfiguration.longPressTimeoutMillis }
        compose.mainClock.autoAdvance = false
        performTouchInput { down(center) }
        if (longPress) compose.mainClock.advanceTimeBy(timeout + 200) else compose.mainClock.advanceTimeByFrame()
        // The card moves under the finger; moveBy is relative to the last pointer position, not to the node.
        repeat(20) {
            performTouchInput { moveBy(Offset(0f, dy / 20)) }
            compose.mainClock.advanceTimeByFrame()
        }
        performTouchInput { up() }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
    }

    private fun assertOrderOnScreen(vararg names: String) {
        val tops = names.map { top(it) }
        assertEquals("cards from top to bottom: $tops", tops.sorted(), tops)
    }

    @Test fun handleDragPastSecondCardMovesFirstCardDown() {
        show()
        val firstTop = top("Claude")

        handle("Claude").drag(centerY("Codex") - centerY("Claude"))

        compose.runOnIdle { assertEquals(listOf(listOf("codex", "claude", "cursor")), saved) }
        assertOrderOnScreen("Codex", "Claude", "Grok Build")
        assertEquals("the first card slot moved", firstTop, top("Codex"), JUMP_TOLERANCE_PX)
    }

    @Test fun longPressOnCardBodyDragsLastCardToTheTop() {
        show()
        val firstTop = top("Claude")

        card("Grok Build").drag(firstTop - top("Grok Build"), longPress = true)

        compose.runOnIdle { assertEquals(listOf(listOf("cursor", "claude", "codex")), saved) }
        assertOrderOnScreen("Grok Build", "Claude", "Codex")
        assertEquals("the first card slot moved", firstTop, top("Grok Build"), JUMP_TOLERANCE_PX)
    }

    @Test fun quickSwipeOnCardBodyScrollsAndDoesNotReorder() {
        show(height = SCROLLING_HEIGHT)
        val before = top("Codex")

        card("Codex").performTouchInput { swipeUp(startY = center.y, endY = center.y - 200.dp.toPx(), durationMillis = 100) }
        compose.waitForIdle()

        compose.runOnIdle { assertEquals(emptyList<List<String>>(), saved) }
        // The swipe reaches the list, so the cards did not swallow it.
        assertTrue("the list did not scroll", top("Codex") < before - with(compose.density) { 40.dp.toPx() })
    }

    @Test fun moveDownAccessibilityActionMovesFirstCard() {
        show()

        val actions = handle("Claude").fetchSemanticsNode().config[SemanticsActions.CustomActions]
        assertEquals(listOf("Move down"), actions.map { it.label })
        compose.runOnUiThread { actions.single { it.label == "Move down" }.action() }

        compose.runOnIdle { assertEquals(listOf(listOf("codex", "claude", "cursor")), saved) }
        assertOrderOnScreen("Codex", "Claude", "Grok Build")
    }

    @Test fun dropInAScrolledListDoesNotJump() {
        show(height = SCROLLING_HEIGHT)
        val list = compose.onNode(hasScrollToIndexAction())
        // Past the hint, then a little further: the first card is partly above the viewport.
        list.performScrollToIndex(1)
        list.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, with(compose.density) { 40.dp.toPx() }) }
        compose.waitForIdle()
        val firstTop = top("Claude")
        val viewportTop = list.fetchSemanticsNode().positionInRoot.y
        assertTrue("the first card should start above the list", firstTop < viewportTop)

        // Keep the held card inside the list, so it does not scroll the list by itself.
        handle("Codex").drag(viewportTop + with(compose.density) { 8.dp.toPx() } - top("Codex"))

        compose.runOnIdle { assertEquals(listOf(listOf("codex", "claude", "cursor")), saved) }
        assertOrderOnScreen("Codex", "Claude")
        assertEquals("the list jumped on drop", firstTop, top("Codex"), JUMP_TOLERANCE_PX)
    }

    private companion object {
        const val CHECKED = "2026-01-01T00:00:00Z"
        const val JUMP_TOLERANCE_PX = 4f
        /** Short enough that the three cards do not fit under the title and tabs. */
        val SCROLLING_HEIGHT = 440.dp
    }
}
