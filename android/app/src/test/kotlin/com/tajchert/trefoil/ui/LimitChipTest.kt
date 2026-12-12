package com.tajchert.trefoil.ui

import com.tajchert.trefoil.core.model.UsageLimitWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LimitChipTest {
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

    @Test fun roundCapsCountTowardsTheArcLength() {
        assertEquals(60f, roundCapSweep(90f, 15f)!!, 0.001f)
        assertEquals(360f, roundCapSweep(360f, 28f)!!, 0.001f)
        // 9% on the innermost of four rings is shorter than its two caps.
        assertNull(roundCapSweep(32.4f, 28.6f))
        assertNull(roundCapSweep(0f, 10f))
    }
}
