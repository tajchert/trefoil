package com.tajchert.trefoil.ui

import com.tajchert.trefoil.core.model.ProviderInstance
import com.tajchert.trefoil.core.model.ProviderUsageLimits
import com.tajchert.trefoil.core.model.UsageLimitWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LimitChipTest {
    private fun provider(id: String, vararg used: Double, enabled: Boolean = true) = ProviderInstance(id, "codex", enabled = enabled,
        usageLimits = ProviderUsageLimits("", used.mapIndexed { i, u -> UsageLimitWindow("$id$i", "w", "Window $i", u) }))

    @Test fun picksTheMinimumRemainingAcrossProvidersAndWindows() {
        assertEquals(38, tightestLimitPercent(listOf(provider("a", 20.0, 30.0), provider("b", 62.0, 10.0))))
    }

    @Test fun ignoresDisabledProviders() {
        assertEquals(80, tightestLimitPercent(listOf(provider("a", 20.0), provider("off", 99.0, enabled = false))))
    }

    @Test fun ignoresClaudeModelScopedWeeklyWindows() {
        val claude = ProviderInstance("c", "claudeAgent", usageLimits = ProviderUsageLimits("", listOf(
            UsageLimitWindow("five_hour", "session", "Session", 40.0),
            UsageLimitWindow("seven_day", "weekly", "Weekly", 30.0),
            UsageLimitWindow("seven_day_fable", "weekly", "Weekly · Fable", 100.0),
        )))
        assertEquals(60, tightestLimitPercent(listOf(claude)))
        val fableOnly = claude.copy(usageLimits = ProviderUsageLimits("", listOf(UsageLimitWindow("seven_day_fable", "weekly", "Weekly · Fable", 100.0))))
        assertNull(tightestLimitPercent(listOf(fableOnly)))
    }

    @Test fun noWindowsMeansNoLimit() {
        assertNull(tightestLimitPercent(emptyList()))
        assertNull(tightestLimitPercent(listOf(ProviderInstance("a", "codex"), ProviderInstance("b", "codex", usageLimits = ProviderUsageLimits("")))))
        assertNull(tightestLimitPercent(listOf(provider("off", 90.0, enabled = false))))
    }

    @Test fun severityUsesTheLimitsTabThresholds() {
        assertEquals(LimitSeverity.Critical, limitSeverity(0))
        assertEquals(LimitSeverity.Critical, limitSeverity(10))
        assertEquals(LimitSeverity.Low, limitSeverity(11))
        assertEquals(LimitSeverity.Low, limitSeverity(30))
        assertEquals(LimitSeverity.Healthy, limitSeverity(31))
    }

    @Test fun descriptionNamesTheLowestLimitWhenKnown() {
        assertEquals("Limits and usage, lowest limit 38% left", limitChipDescription(38))
        assertEquals("Limits and usage", limitChipDescription(null))
    }

    private fun arc(label: String, used: Double, pace: LimitPace) = LimitArc(label, "codex", label, UsageLimitWindow(label, "w", "Window", used), pace)

    @Test fun listsEachArcWithItsPace() {
        val arcs = listOf(arc("Claude", 90.0, LimitPace.TooFast), arc("Codex", 60.0, LimitPace.OnPace), arc("Grok", 100.0, LimitPace.Reached))
        assertEquals("Claude 10% left, too fast; Codex 40% left, on pace; Grok limit reached", limitArcsSummary(arcs))
        assertEquals("Limits and usage, Claude 10% left, too fast; Codex 40% left, on pace; Grok limit reached", limitArcsDescription(arcs))
        assertEquals("Limits & usage · Claude 10% left, too fast; Codex 40% left, on pace; Grok limit reached", limitArcsTooltip(arcs))
    }

    @Test fun noArcsFallBackToThePlainLabel() {
        assertNull(limitArcsSummary(emptyList()))
        assertEquals("Limits and usage", limitArcsDescription(emptyList()))
        assertEquals("Limits & usage", limitArcsTooltip(emptyList()))
    }

    @Test fun numberComesFromTheLowestShownArc() {
        val arcs = listOf(arc("a", 20.0, LimitPace.OnPace), arc("b", 70.0, LimitPace.TooFast), arc("c", 70.0, LimitPace.OnPace))
        assertEquals("b", tightestLimitArc(arcs)?.instanceId)
        assertNull(tightestLimitArc(emptyList()))
    }

    @Test fun onlyTheFirstFourArcsAreShown() {
        val arcs = (1..5).map { arc("p$it", if (it == 5) 99.0 else 10.0 * it, LimitPace.OnPace) }
        assertEquals(listOf("p1", "p2", "p3", "p4"), shownLimitArcs(arcs).map { it.instanceId })
        assertEquals("p4", tightestLimitArc(arcs)?.instanceId)
        assertEquals(false, limitArcsSummary(arcs)!!.contains("p5"))
    }
}
