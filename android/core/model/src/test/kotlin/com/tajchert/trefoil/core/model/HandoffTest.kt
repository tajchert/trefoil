package com.tajchert.trefoil.core.model

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HandoffTest {
    private fun handoff(state: HandoffState, threadId: String? = null) = ThreadHandoff(state, "h1", "env-b", "Mac mini", threadId = threadId)

    @Test fun onlyAMoveUnderWayOrDoneClosesTheComposer() {
        assertFalse((null as ThreadHandoff?).closesComposer)
        assertFalse(handoff(HandoffState.Pending).closesComposer)
        assertFalse(handoff(HandoffState.Failed).closesComposer)
        assertTrue(handoff(HandoffState.Departing).closesComposer)
        assertTrue(handoff(HandoffState.Departed).closesComposer)
    }

    @Test fun aMoveStartsWithoutOneOrAfterAFailure() {
        assertTrue((null as ThreadHandoff?).canStartHandoff)
        assertTrue(handoff(HandoffState.Failed).canStartHandoff)
        assertFalse(handoff(HandoffState.Pending).canStartHandoff)
        assertFalse(handoff(HandoffState.Departing).canStartHandoff)
        assertFalse(handoff(HandoffState.Departed).canStartHandoff)
    }

    @Test fun selectedHandoffPrefersTheProjectionAndFallsBackToTheShellRow() {
        val row = ThreadSummary("t", "p", "T", handoff = handoff(HandoffState.Pending))
        val state = ClientState(selectedThreadId = "t", threads = listOf(row))
        assertEquals(HandoffState.Pending, state.selectedHandoff?.state)
        assertEquals(HandoffState.Departing, state.copy(selectedThreadHandoff = handoff(HandoffState.Departing)).selectedHandoff?.state)
        assertNull(state.copy(selectedThreadId = "other").selectedHandoff)
    }

    @Test fun oldShellCachesWithoutHandoffStillDecode() {
        val json = Json { ignoreUnknownKeys = true }
        val decoded = json.decodeFromString(ThreadSummary.serializer(), """{"id":"t","projectId":"p","title":"T"}""")
        assertNull(decoded.handoff)
        val moved = ThreadSummary("t", "p", "T", handoff = handoff(HandoffState.Departed, "t2"))
        assertEquals(moved, json.decodeFromString(ThreadSummary.serializer(), json.encodeToString(ThreadSummary.serializer(), moved)))
    }

    @Test fun movedCopiesHideOnlyWhenTheirContinuationIsListed() {
        val copy = ThreadSummary("old", "p", "Copy", handoff = ThreadHandoff(HandoffState.Departed, "h", "env-b", "B", threadId = "new"))
        val continuation = ThreadSummary("new", "p", "Continues")
        assertEquals(emptySet<String>(), movedThreadCopyIds(listOf(copy), "env-a"))
        assertEquals(setOf("old"), movedThreadCopyIds(listOf(copy), "env-a", setOf(ThreadTarget("env-b", "new"))))
        // Only a continuation in the named environment counts as listed here.
        assertEquals(emptySet<String>(), movedThreadCopyIds(listOf(copy, continuation), "env-a"))
        assertEquals(setOf("old"), movedThreadCopyIds(listOf(copy, continuation), "env-b"))
        assertEquals("An archived continuation is not listed", emptySet<String>(), movedThreadCopyIds(listOf(copy, continuation.copy(archived = true)), "env-b"))
        assertEquals(emptySet<String>(), movedThreadCopyIds(listOf(copy, continuation.copy(deletedAt = "2026-12-01T00:00:00Z")), "env-b"))
        // Moves under way leave the copy listed.
        val departing = copy.copy(handoff = ThreadHandoff(HandoffState.Departing, "h", "env-b", "B"))
        assertEquals(emptySet<String>(), movedThreadCopyIds(listOf(departing), "env-a", setOf(ThreadTarget("env-b", "new"))))
    }

    @Test fun aListedContinuationHidesTheSourceItNames() {
        // The source's own server never recorded the move as done.
        val source = ThreadSummary("old", "p", "Copy")
        val continuation = ThreadSummary("new", "p", "Continues", movedFrom = ThreadTarget("env-a", "old"))
        assertEquals(setOf("old"), movedThreadCopyIds(listOf(source, continuation), "env-a"))
        assertEquals("An equal id on another environment stays", emptySet<String>(), movedThreadCopyIds(listOf(source, continuation), "env-b"))
        assertEquals("An archived continuation is not listed", emptySet<String>(), movedThreadCopyIds(listOf(source, continuation.copy(archived = true)), "env-a"))
        assertEquals("Listed for another machine", setOf("old"), movedThreadCopyIds(listOf(source), "env-a", otherSources = setOf(ThreadTarget("env-a", "old"))))
        assertEquals(emptySet<String>(), movedThreadCopyIds(listOf(source), "env-a", otherSources = setOf(ThreadTarget("env-b", "old"))))
        assertEquals(emptySet<String>(), movedThreadCopyIds(listOf(source.copy(movedFrom = ThreadTarget("env-a", "old"))), "env-a"))
        val json = Json { ignoreUnknownKeys = true }
        assertEquals(continuation, json.decodeFromString(ThreadSummary.serializer(), json.encodeToString(ThreadSummary.serializer(), continuation)))
    }

    @Test fun theMoveMessageNeedsALinkedSenderAndItsId() {
        assertTrue(isThreadMoveMessage("thread:import:0a1b2c:continue", linkedSender = true))
        assertFalse(isThreadMoveMessage("thread:import:0a1b2c:continue", linkedSender = false))
        assertFalse(isThreadMoveMessage("thread:import:XYZ:continue", linkedSender = true))
        assertFalse(isThreadMoveMessage("message-1", linkedSender = true))
    }

    @Test fun requestDisplayFollowsStatusAndVisibility() {
        val request = HandoffRequest("i", "t", HandoffRequestStatus.Pending)
        assertEquals(HandoffRequestDisplay.Pending, request.display())
        assertEquals(HandoffRequestDisplay.PendingElsewhere("Waiting in the original thread"), request.copy(inherited = true).display())
        assertEquals(HandoffRequestDisplay.Answered(true, "Accepted"), request.copy(status = HandoffRequestStatus.Accepted).display())
        assertEquals(HandoffRequestDisplay.Answered(true, "Accepted for Mac mini"), request.copy(status = HandoffRequestStatus.Accepted, acceptedLabel = "Mac mini").display())
        assertEquals(HandoffRequestDisplay.Answered(false, "Move failed: Target offline"), request.copy(status = HandoffRequestStatus.Accepted, acceptedLabel = "Mac mini", acceptedHandoffId = "h", failure = "Target offline").display())
        assertEquals(HandoffRequestDisplay.Answered(false, "Declined"), request.copy(status = HandoffRequestStatus.Declined).display())
        assertEquals(HandoffRequestDisplay.Answered(false, "Closed"), request.copy(status = HandoffRequestStatus.Cancelled).display())
    }

    private val ready = ThreadHandoffOption("a", "A")
    private val blocked = ThreadHandoffOption("b", "B", reason = "Offline")
    private val pick = ThreadHandoffOption("c", "C", reason = "No project", projectSelectionRequired = true, projectChoices = listOf(HandoffProjectChoice("p1", "Trefoil", "/src/trefoil")))

    @Test fun defaultTargetIsThePreferredOrOnlyMovableMachine() {
        assertEquals(ready, defaultHandoffTarget(listOf(ready, blocked), null))
        assertEquals(pick, defaultHandoffTarget(listOf(ready, blocked, pick), "c"))
        assertNull(defaultHandoffTarget(listOf(ready, pick), null))
        // A preferred machine that cannot take the thread falls back to the only one that can.
        assertEquals(ready, defaultHandoffTarget(listOf(ready, blocked), "b"))
        assertNull(defaultHandoffTarget(listOf(blocked), null))
    }

    @Test fun requestTargetIsTheWantedMachineWhileItCanTakeTheThread() {
        assertEquals(ready, handoffRequestTarget(listOf(ready, blocked), "a"))
        assertNull(handoffRequestTarget(listOf(ready, blocked), "b"))
        assertNull(handoffRequestTarget(listOf(ready), null))
        assertEquals(pick, handoffRequestTarget(listOf(pick), "c"))
    }

    @Test fun projectIsPickedSuggestedOrLeftToTheServer() {
        assertEquals(HandoffProjectResolution(null, true), handoffProject(ready, null))
        assertEquals(HandoffProjectResolution(null, false), handoffProject(pick, null))
        assertEquals(HandoffProjectResolution(null, false), handoffProject(pick, "unknown"))
        assertEquals(HandoffProjectResolution("p1", true), handoffProject(pick, "p1"))
        // The agent's project holds only for the machine it suggested.
        assertEquals(HandoffProjectResolution("p9", true), handoffProject(pick, null, suggestedEnvironmentId = "c", suggestedProjectId = "p9"))
        assertEquals(HandoffProjectResolution(null, false), handoffProject(pick, null, suggestedEnvironmentId = "a", suggestedProjectId = "p9"))
    }
}
