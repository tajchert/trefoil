package com.tajchert.trefoil.core.model

import org.junit.Assert.assertEquals
import org.junit.Test

class SearchHistoryTest {
    @Test fun newestFirstTrimmedAndWithoutRepeats() {
        assertEquals(listOf("diff"), rememberSearchQuery(emptyList(), "  diff  "))
        assertEquals(listOf("ssh", "diff"), rememberSearchQuery(listOf("diff"), "ssh"))
        assertEquals(listOf("diff", "ssh"), rememberSearchQuery(listOf("ssh", "diff"), "diff "))
    }

    @Test fun aBlankQueryIsNotKept() {
        assertEquals(listOf("diff"), rememberSearchQuery(listOf("diff"), "   "))
    }

    @Test fun keepsOnlyTheLastTen() {
        val history = (1..12).fold(emptyList<String>()) { kept, n -> rememberSearchQuery(kept, "q$n") }
        assertEquals((12 downTo 3).map { "q$it" }, history)
    }
}
