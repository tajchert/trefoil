package com.tajchert.trefoil.ui.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The conversation header's "Full screen" action: an icon from a 320dp pane, otherwise the first entry of the thread menu. */
class HeaderBudgetFullScreenTest {
    @Test fun withoutFullScreenTheBudgetIsUnchanged() {
        listOf(336f, 520f, 840f).forEach { pane ->
            val plain = headerBudget(1280f, pane, 1f, true, true, true)
            assertEquals(plain, headerBudget(1280f, pane, 1f, true, true, true, fullScreen = false))
            assertFalse(plain.fullScreen); assertFalse(plain.menuFullScreen)
        }
    }

    @Test fun iconFromA320dpPaneOtherwiseTheMenu() {
        // Book posture on a 673dp fold: the conversation region is 330dp, the icon still fits beside the toggle and menu.
        with(headerBudget(673f, 330f, 1f, true, true, true, fullScreen = true)) { assertTrue(fullScreen); assertFalse(menuFullScreen); assertTrue(toggle) }
        with(headerBudget(673f, 319f, 1f, true, true, true, fullScreen = true)) { assertFalse(fullScreen); assertTrue(menuFullScreen) }
        with(headerBudget(1280f, 840f, 2f, true, true, true, fullScreen = true)) { assertTrue(fullScreen); assertFalse(menuFullScreen) }
    }

    @Test fun fullScreenDoesNotTakeAChipSlot() {
        val chips = headerBudget(1280f, 840f, 1f, true, true, true, issues = true)
        assertEquals(chips.copy(fullScreen = true), headerBudget(1280f, 840f, 1f, true, true, true, issues = true, fullScreen = true))
    }
}
