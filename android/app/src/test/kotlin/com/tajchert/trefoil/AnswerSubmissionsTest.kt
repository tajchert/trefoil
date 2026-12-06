package com.tajchert.trefoil

import org.junit.Assert.*
import org.junit.Test

class AnswerSubmissionsTest {
    @Test fun claimsOnceUntilSettled() {
        val guard = AnswerSubmissions()
        assertTrue(guard.tryStart("r", "t"))
        assertFalse(guard.tryStart("r", "t"))
        assertEquals(setOf("r"), guard.pending.value)
    }

    @Test fun failureFreesAtOnce() {
        val guard = AnswerSubmissions()
        guard.reconcile("t", setOf("r"))
        guard.tryStart("r", "t")
        guard.settled("r", success = false)
        assertTrue(guard.pending.value.isEmpty())
        assertTrue(guard.tryStart("r", "t"))
    }

    @Test fun successHoldsUntilTheRequestLeavesItsThread() {
        val guard = AnswerSubmissions()
        guard.reconcile("t", setOf("r"))
        guard.tryStart("r", "t")
        guard.settled("r", success = true)
        assertFalse(guard.tryStart("r", "t"))
        // Another thread selected: its requests say nothing about r.
        guard.reconcile("other", emptySet())
        assertEquals(setOf("r"), guard.pending.value)
        guard.reconcile("t", setOf("r"))
        assertEquals(setOf("r"), guard.pending.value)
        guard.reconcile("t", emptySet())
        assertTrue(guard.pending.value.isEmpty())
    }

    @Test fun inFlightIsHeldEvenIfTheRequestDisappears() {
        val guard = AnswerSubmissions()
        guard.tryStart("r", "t")
        guard.reconcile("t", emptySet())
        assertEquals(setOf("r"), guard.pending.value)
        // Settling after the request already left releases it.
        guard.settled("r", success = true)
        assertTrue(guard.pending.value.isEmpty())
    }
}
