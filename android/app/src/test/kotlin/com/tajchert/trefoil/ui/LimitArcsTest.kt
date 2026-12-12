package com.tajchert.trefoil.ui

import com.tajchert.trefoil.core.model.ProviderInstance
import com.tajchert.trefoil.core.model.ProviderUsageLimits
import com.tajchert.trefoil.core.model.UsageLimitWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant

class LimitArcsTest {
    private val now = Instant.parse("2026-06-10T12:00:00Z").toEpochMilli()
    private fun at(minutesFromNow: Long) = Instant.ofEpochMilli(now + minutesFromNow * 60_000).toString()

    private fun window(id: String, used: Double, resetsInMins: Long? = null, durationMins: Int? = null) =
        UsageLimitWindow(id, "other", id, used, resetsInMins?.let(::at), durationMins)

    private fun provider(id: String, vararg windows: UsageLimitWindow, driver: String = "codex", enabled: Boolean = true) =
        ProviderInstance(id, driver, enabled = enabled, usageLimits = ProviderUsageLimits("", windows.toList()))

    private fun picked(vararg windows: UsageLimitWindow, driver: String = "codex") =
        providerLimitArc(provider("p", *windows, driver = driver), now)?.window?.id

    @Test fun picksTheWindowWithTheLeastLeft() {
        val arc = providerLimitArc(provider("codex", window("weekly", 60.0, 5000, 10080), window("5h", 90.0, 100, 300)), now)!!
        assertEquals("5h", arc.window.id)
        assertEquals(10, arc.remainingPercent)
        assertEquals("codex", arc.instanceId)
        assertEquals("codex", arc.driver)
        assertEquals("Codex", arc.label)
    }

    @Test fun skipsClaudeModelScopedAndNonFiniteWindows() {
        assertEquals("seven_day", picked(window("seven_day_fable", 100.0), window("seven_day", 30.0), window("broken", Double.NaN), driver = "claudeAgent"))
        assertNull(picked(window("seven_day_fable", 100.0), driver = "claudeAgent"))
        assertEquals("seven_day_x", picked(window("seven_day_x", 100.0), window("other", 1.0)))
    }

    @Test fun prefersWindowsThatHaveNotReset() {
        assertEquals("weekly", picked(window("5h", 100.0, -1, 300), window("weekly", 20.0, 5000, 10080)))
        assertEquals("5h", picked(window("5h", 100.0, -1, 300), window("weekly", 20.0, -1, 10080)))
    }

    @Test fun tiesGoToTheShorterWindowThenServerOrder() {
        assertEquals("5h", picked(window("unknown", 50.0), window("weekly", 50.0, durationMins = 10080), window("5h", 50.0, durationMins = 300)))
        assertEquals("first", picked(window("first", 50.0, durationMins = 300), window("second", 50.0, durationMins = 300)))
        assertEquals("first", picked(window("first", 50.0), window("second", 50.0)))
    }

    @Test fun noArcWithoutAnEnabledProviderWithWindows() {
        assertNull(providerLimitArc(provider("off", window("w", 10.0), enabled = false), now))
        assertNull(providerLimitArc(provider("empty"), now))
        assertNull(providerLimitArc(ProviderInstance("none", "codex"), now))
    }

    @Test fun paceComparesUseWithElapsedTime() {
        // Halfway through a 5h window.
        assertEquals(LimitPace.OnPace, limitPace(window("w", 52.0, 150, 300), now))
        assertEquals(LimitPace.OnPace, limitPace(window("w", 10.0, 150, 300), now))
        assertEquals(LimitPace.TooFast, limitPace(window("w", 60.0, 150, 300), now))
        // Little left but nearly reset is still on pace.
        assertEquals(LimitPace.OnPace, limitPace(window("w", 90.0, 15, 300), now))
        assertEquals(LimitPace.Reached, limitPace(window("w", 100.0, 150, 300), now))
    }

    @Test fun freshWindowTrustsShareLeftOverPace() {
        assertEquals(LimitPace.OnPace, limitPace(window("w", 6.0, 299, 300), now))
        assertEquals(LimitPace.TooFast, limitPace(window("w", 75.0, 299, 300), now))
        assertEquals(LimitPace.TooFast, limitPace(window("w", 20.0, 260, 300), now))
    }

    @Test fun unknownPaceWarnsFromThirtyPercentLeft() {
        assertEquals(LimitPace.TooFast, limitPace(window("w", 70.0), now))
        assertEquals(LimitPace.OnPace, limitPace(window("w", 69.0, resetsInMins = 100), now))
        assertEquals(LimitPace.TooFast, limitPace(window("w", 80.0, durationMins = 300), now))
        assertEquals(LimitPace.Reached, limitPace(window("w", 100.0), now))
    }

    @Test fun paceLabels() {
        assertEquals(listOf("on pace", "too fast", "limit reached"), LimitPace.entries.map(::limitPaceLabel))
    }

    private val providers = listOf(
        provider("a", window("a", 10.0)), provider("b", window("b", 20.0)), provider("c", window("c", 30.0)),
        provider("off", window("off", 40.0), enabled = false), ProviderInstance("nolimits", "codex"),
    )

    private fun ordered(vararg order: String) = orderLimitProviders(providers, order.toList()).map { it.instanceId }

    @Test fun savedIdsComeFirstAndTheRestKeepServerOrder() {
        assertEquals(listOf("a", "b", "c"), ordered())
        assertEquals(listOf("c", "a", "b"), ordered("c"))
        assertEquals(listOf("b", "c", "a"), ordered("gone", "b", "off", "c", "b", "nolimits"))
    }

    @Test fun arcsFollowTheOrderAndSkipProvidersWithoutAWindow() {
        val withEmpty = providers + provider("empty")
        assertEquals(listOf("b", "a", "c"), limitArcs(withEmpty, listOf("empty", "b"), now).map { it.instanceId })
    }

    @Test fun movingReordersTheVisibleIds() {
        val visible = listOf("a", "b", "c")
        assertEquals(listOf("c", "a", "b"), moveLimitOrder(emptyList(), visible, 2, 0))
        assertEquals(listOf("b", "c", "a"), moveLimitOrder(emptyList(), visible, 0, 2))
        assertEquals(visible, moveLimitOrder(emptyList(), visible, 1, 1))
        assertEquals(visible, moveLimitOrder(emptyList(), visible, -1, 0))
        assertEquals(visible, moveLimitOrder(emptyList(), visible, 0, 3))
    }

    @Test fun movingKeepsSavedIdsThatAreNotVisible() {
        assertEquals(listOf("b", "a", "x", "y"), moveLimitOrder(listOf("x", "a", "y", "b", "x"), listOf("a", "b"), 1, 0))
        assertEquals(listOf("a", "b", "x"), moveLimitOrder(listOf("x", "b", "a"), listOf("a", "b"), 5, 0))
    }

    @Test fun savedOrderSurvivesStorageAndACorruptValueReadsAsEmpty() {
        val ids = listOf("claude_work", "codex")
        assertEquals(ids, decodeLimitOrder(encodeLimitOrder(ids)))
        assertEquals(emptyList<String>(), decodeLimitOrder(null))
        assertEquals(emptyList<String>(), decodeLimitOrder("not json"))
        assertEquals(emptyList<String>(), decodeLimitOrder("""{"a":1}"""))
    }
}
