package com.tajchert.trefoil.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ThreadGroupsTest {
    @Test fun adjacentGroupMembersKeepsGroupsTogetherAtFirstMembersPosition() {
        val ungrouped = listOf(
            ThreadSummary("u1", "p", "Ungrouped 1"),
            ThreadSummary("u2", "p", "Ungrouped 2"),
        )
        assertSame(ungrouped, adjacentGroupMembers(ungrouped))

        val g1 = ThreadGroup("g1", "Launch")
        val g2 = ThreadGroup("g2", "Cleanup")
        val rows = listOf(
            ThreadSummary("a", "p", "A"),
            ThreadSummary("b1", "p", "B1", group = g1),
            ThreadSummary("c", "p", "C"),
            ThreadSummary("d1", "p", "D1", group = g2),
            ThreadSummary("b2", "p", "B2", group = g1),
            ThreadSummary("d2", "p", "D2", group = g2),
            ThreadSummary("b3", "p", "B3", group = g1),
        )
        assertEquals(
            listOf("a", "b1", "b2", "b3", "c", "d1", "d2"),
            adjacentGroupMembers(rows).map { it.id },
        )
    }

    @Test fun groupNamesAreCleanedTheWayTheServerRequires() {
        assertEquals("Launch week", threadGroupName("  Launch\nweek  "))
        assertEquals(80, threadGroupName("x".repeat(200))!!.length)
        assertNull(threadGroupName(" \t "))
    }

    @Test fun listedGroupsNeedAnUnsettledMemberAndAreSortedByName() {
        val launch = ThreadGroup("g1", "launch")
        val cleanup = ThreadGroup("g2", "Cleanup")
        val done = ThreadGroup("g3", "Done")
        val gone = ThreadGroup("g4", "Gone")
        val threads = listOf(
            ThreadSummary("a", "p", "A", group = launch),
            ThreadSummary("b", "p", "B", group = cleanup),
            ThreadSummary("c", "p", "C", group = done, settledOverride = "settled"),
            ThreadSummary("d", "p", "D", group = gone, archived = true),
        )
        assertEquals(listOf(cleanup, launch), listedThreadGroups(threads))
    }

    @Test fun threadGroupRowsComputesHeadingAndLastFlagByIdentity() {
        val g1 = ThreadGroup("g1", "Cross-machine")
        val first = ThreadSummary("same-id", "p1", "Local", group = g1)
        val second = ThreadSummary("same-id", "p1", "Local", group = g1)
        val plain = ThreadSummary("plain", "p1", "Plain")

        val outlines = threadGroupRows(listOf(plain, first, second))
        assertNull(outlines[plain])
        assertEquals(ThreadGroupRow("g1", "Cross-machine  ·  2", isLast = false), outlines[first])
        assertEquals(ThreadGroupRow("g1", heading = null, isLast = true), outlines[second])
        assertTrue(threadGroupRows(listOf(plain)).isEmpty())
    }
}
