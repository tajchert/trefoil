package com.tajchert.trefoil.core.model

import com.tajchert.trefoil.core.model.AgentAlertKind.Approval
import com.tajchert.trefoil.core.model.AgentAlertKind.Failed
import com.tajchert.trefoil.core.model.AgentAlertKind.Finished
import com.tajchert.trefoil.core.model.AgentAlertKind.Input
import com.tajchert.trefoil.core.model.AwarenessPhase.Completed
import com.tajchert.trefoil.core.model.AwarenessPhase.Running
import com.tajchert.trefoil.core.model.AwarenessPhase.Starting
import com.tajchert.trefoil.core.model.AwarenessPhase.WaitingForApproval
import com.tajchert.trefoil.core.model.AwarenessPhase.WaitingForInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentAwarenessTest {
    private fun thread(id: String = "t", status: String = "idle", run: String? = null) =
        ThreadSummary(id, "p", "Title $id", status = status, activityRunStatus = run)

    private fun child(id: String, parent: String, kind: String? = "approval", updatedAt: String? = null) = ThreadSummary(
        id, "p", "child", status = "running", activityRunStatus = "running", parentThreadId = parent,
        relationshipToParent = "subagent", creationSource = "mcp", pendingRequestKind = kind, updatedAt = updatedAt,
    )

    private fun phase(row: ThreadSummary, others: List<ThreadSummary> = emptyList()) = threadAwareness(row, listOf(row) + others, 0)

    @Test fun phaseFromRunStatus() {
        val cases = listOf(
            "preparing" to Starting, "starting" to Starting, "running" to Running, "waiting" to Running,
            "completed" to Completed, "failed" to AwarenessPhase.Failed,
            "idle" to null, "queued" to null, "interrupted" to null, "cancelled" to null, "rolled_back" to null, "brand_new" to null,
        )
        for ((status, expected) in cases) {
            assertEquals(status, expected, phase(thread(status = status)))
            // activityRunStatus wins over status.
            assertEquals(status, expected, phase(thread(status = "idle", run = status)))
        }
        assertEquals(Running, phase(thread(status = "completed", run = "running")))
    }

    @Test fun ownRequestOutranksRunStatus() {
        val base = thread(status = "completed")
        assertEquals(WaitingForInput, phase(base.copy(pendingRequestKind = "user_input")))
        assertEquals(WaitingForApproval, phase(base.copy(pendingRequestKind = "command_approval")))
        assertEquals(WaitingForApproval, phase(base.copy(pendingRequestKind = "anything_new")))
        assertEquals(Completed, phase(base.copy(pendingRequestKind = "auth_refresh")))
    }

    @Test fun unlistedArchivedAndDeletedThreadsHaveNoPhase() {
        val base = thread(status = "running")
        listOf(
            base.copy(relationshipToParent = "subagent"), base.copy(sideChat = true), base.copy(workflowStep = true),
            base.copy(archivedAt = "2026-11-01T00:00:00Z"), base.copy(archived = true), base.copy(deletedAt = "2026-11-01T00:00:00Z"),
        ).forEach { assertNull(it.toString(), phase(it)) }
        assertEquals(Running, phase(base.copy(relationshipToParent = "fork")))
    }

    @Test fun backgroundWorkAndMonitorWakeHoldCompletion() {
        val done = thread(status = "completed")
        assertEquals(Running, phase(done.copy(completionHeldBackgroundWork = true)))
        assertEquals(Running, phase(done.copy(monitorHoldsWakeCompletion = true)))
        assertEquals(Completed, phase(done.copy(latestRunBackgroundWake = true)))
    }

    @Test fun delegatedTaskOutcomeIsSilentButItsRequestsAreNot() {
        val delegated = thread(status = "completed").copy(delegatedFrom = ThreadDelegatedFrom("laptop", "parent", "Parent"))
        assertNull(phase(delegated))
        assertNull(phase(delegated.copy(status = "failed")))
        assertEquals(Running, phase(delegated.copy(status = "running")))
        assertEquals(WaitingForApproval, phase(delegated.copy(status = "running", pendingRequestKind = "approval")))
    }

    @Test fun aThreadACaptainTookOverStillReportsItsOutcome() {
        val held = thread(status = "completed").copy(delegatedFrom = ThreadDelegatedFrom("laptop", "captain", "Captain", claimId = "claim-1"))
        assertEquals(Completed, phase(held))
        assertEquals(AwarenessPhase.Failed, phase(held.copy(status = "failed")))
    }

    @Test fun stopRequestedCompletionIsSilent() {
        assertNull(phase(thread(status = "completed").copy(latestRunStopRequested = true)))
        assertEquals(AwarenessPhase.Failed, phase(thread(status = "failed").copy(latestRunStopRequested = true)))
    }

    @Test fun aQuietScheduledCheckIsSilentButItsFailureIsNot() {
        assertNull(phase(thread(status = "completed").copy(latestRunQuiet = true)))
        assertEquals(AwarenessPhase.Failed, phase(thread(status = "failed").copy(latestRunQuiet = true)))
    }

    @Test fun settledOverrideHidesTerminalAndMonitorHeldWorkButNotBackgroundHeldOrLiveWork() {
        fun settled(row: ThreadSummary) = phase(row.copy(settledOverride = "settled"))
        assertNull(settled(thread(status = "completed")))
        assertNull(settled(thread(status = "failed")))
        assertNull(settled(thread(status = "completed").copy(monitorHoldsWakeCompletion = true)))
        assertEquals(Running, settled(thread(status = "completed").copy(completionHeldBackgroundWork = true)))
        assertEquals(Running, settled(thread(status = "running")))
        assertEquals(WaitingForApproval, settled(thread(status = "completed").copy(pendingRequestKind = "approval")))
        assertEquals(Completed, phase(thread(status = "completed").copy(settledOverride = "unsettled")))
    }

    @Test fun snoozedCompletionIsSilentButFailureAndRequestsAreNot() {
        val snoozed = thread(status = "completed").copy(
            snoozedAt = "2026-11-24T10:00:00Z", snoozedUntil = "2026-11-24T12:00:00Z", latestRunCompletedAt = "2026-11-24T11:00:00Z",
        )
        assertNull(phase(snoozed))
        assertNull(phase(snoozed.copy(snoozedAt = null)))
        // Completed before the snooze was set, after it expired, or without a completion time: still news.
        assertEquals(Completed, phase(snoozed.copy(latestRunCompletedAt = "2026-11-24T09:00:00Z")))
        assertEquals(Completed, phase(snoozed.copy(latestRunCompletedAt = "2026-11-24T12:00:00Z")))
        assertEquals(Completed, phase(snoozed.copy(latestRunCompletedAt = null)))
        assertEquals(Completed, phase(snoozed.copy(snoozedUntil = "not a date")))
        // A waiting guest message wakes it.
        assertEquals(Completed, phase(snoozed.copy(pendingGuestMessageCount = 1)))
        assertEquals(AwarenessPhase.Failed, phase(snoozed.copy(status = "failed")))
        assertEquals(WaitingForApproval, phase(snoozed.copy(pendingRequestKind = "approval")))
        assertEquals(WaitingForInput, phase(snoozed.copy(pendingRequestKind = "user_input", pendingRequestCreatedAt = "2026-11-24T09:00:00Z")))
    }

    @Test fun waitingChildMapsToTopLevelAncestor() {
        val parent = thread("parent", status = "completed")
        assertEquals(WaitingForApproval, phase(parent, listOf(child("c", "parent"))))
        // Through a side chat and a nested subagent.
        val side = ThreadSummary("side", "p", "side", parentThreadId = "parent", sideChat = true)
        assertEquals(WaitingForApproval, phase(parent, listOf(side, child("mid", "side", kind = null), child("leaf", "mid"))))
        // The child itself is never listed, and an orphan or a cycle maps nowhere.
        assertNull(phase(child("c", "parent"), listOf(parent)))
        assertEquals(Completed, phase(parent, listOf(child("orphan", "missing"))))
        assertEquals(Completed, phase(parent, listOf(child("a", "b", kind = null), child("b", "a"))))
    }

    @Test fun childRequestEligibilityFollowsSubagentAwaitsUser() {
        val parent = thread("parent", status = "running")
        val base = child("c", "parent")
        val cases = listOf(
            base to WaitingForApproval,
            base.copy(pendingRequestKind = "auth_refresh") to Running,
            base.copy(pendingRequestKind = "user_input") to Running,
            base.copy(pendingRequestKind = "user_input", pendingRequestUserOnly = true) to WaitingForInput,
            base.copy(creationSource = "provider") to Running,
            base.copy(activityRunStatus = null) to Running,
            base.copy(archivedAt = "2026-11-01T00:00:00Z") to Running,
            base.copy(relationshipToParent = null, sideChat = true) to Running,
            base.copy(pendingRequestKind = null) to Running,
        )
        cases.forEach { (row, expected) -> assertEquals(row.toString(), expected, phase(parent, listOf(row))) }
        // Own request outranks the child's.
        assertEquals(WaitingForInput, phase(parent.copy(pendingRequestKind = "user_input"), listOf(base)))
    }

    @Test fun newestWaitingChildDecides() {
        val parent = thread("parent", status = "running")
        val approval = child("a", "parent", updatedAt = "2026-11-24T10:00:00Z")
        val input = child("b", "parent", updatedAt = "2026-11-24T11:00:00Z").copy(pendingRequestKind = "user_input", pendingRequestUserOnly = true)
        assertEquals(WaitingForInput, phase(parent, listOf(approval, input)))
        assertEquals(WaitingForApproval, phase(parent, listOf(approval.copy(updatedAt = "2026-11-24T12:00:00Z"), input)))
    }

    // --- agentAlertStep ---

    private val env = "env"

    /** Runs observations in order, each a list of rows at a time, returning every step. */
    private fun run(vararg observations: Pair<Long, List<ThreadSummary>>, start: AgentAlertTrack = baseline(emptyList())): List<AgentAlertStep> {
        var track = start
        return observations.map { (now, rows) -> agentAlertStep(track, env, connected = true, fresh = true, threads = rows, now = now).also { track = it.track } }
    }

    private fun baseline(rows: List<ThreadSummary>) = agentAlertStep(AgentAlertTrack(), env, true, true, rows, 0).track

    private fun AgentAlertStep.kinds() = alerts.map { it.threadId to it.kind }

    @Test fun blockedToolCallsAlertAsInputAndStayUntilTheThreadIsOpened() {
        val at = "1970-01-01T00:00:01Z"
        val denied = thread("a", "completed").copy(latestRunId = "r", latestRunCompletedAt = at, latestRunPermissionDenied = true,
            completionHeldBackgroundWork = true, monitorHoldsWakeCompletion = true)
        val due = 1_000 + AGENT_COMPLETION_CONFIRM_MS
        val steps = run(0L to listOf(thread("a", "running")), 1_000L to listOf(denied), due to listOf(denied), due + 1 to listOf(denied),
            due + 2 to listOf(denied.copy(lastVisitedAt = "1970-01-01T00:01:00Z")))
        assertEquals(emptyList<Any>(), steps[1].kinds())
        assertEquals(listOf("a" to Input), steps[2].kinds())
        assertEquals(emptyList<Any>(), steps[3].kinds()); assertEquals(emptySet<String>(), steps[3].clear)
        assertEquals(emptyList<Any>(), steps[4].kinds()); assertEquals("opened", setOf("a"), steps[4].clear)
        // A reconnect keeps it, a new run clears it, and a real request still alerts over it.
        val offline = agentAlertStep(steps[3].track, env, false, false, listOf(denied), due + 2).track
        assertEquals(emptySet<String>(), agentAlertStep(offline, env, true, true, listOf(denied), due + 3).clear)
        assertEquals(setOf("a"), run(due + 2 to listOf(thread("a", "running").copy(latestRunId = "r2")), start = steps[3].track).single().clear)
        val asked = run(due + 2 to listOf(denied.copy(pendingRequestKind = "user_input", pendingRequestId = "q")), start = steps[3].track).single()
        assertEquals(listOf("a" to Input), asked.kinds()); assertEquals(setOf("a"), asked.clear)
        // Opened before the completion confirmed: only a finished run is left to tell, once nothing holds it.
        val seen = denied.copy(lastVisitedAt = at)
        assertEquals(Running, phase(seen)); assertEquals(Running, phase(seen.copy(completionHeldBackgroundWork = false)))
        val over = seen.copy(completionHeldBackgroundWork = false, monitorHoldsWakeCompletion = false)
        assertEquals(listOf("a" to Finished), run(due to listOf(over), start = steps[1].track).single().kinds())
        assertEquals(listOf(emptyList(), emptyList(), listOf("a" to Finished)),
            run(due to listOf(seen), due + 1 to listOf(over), due + 1 + AGENT_COMPLETION_CONFIRM_MS to listOf(over), start = steps[1].track).map { it.kinds() })
        assertNull("settled", phase(denied.copy(settledOverride = "settled")))
    }

    @Test fun aRunThatAlertedForBlockedToolCallsDoesNotAlertAgainWhenItsHeldWorkEnds() {
        val denied = thread("a", "completed").copy(latestRunId = "r", latestRunCompletedAt = "1970-01-01T00:00:01Z",
            latestRunPermissionDenied = true, completionHeldBackgroundWork = true)
        val seen = denied.copy(lastVisitedAt = "1970-01-01T00:00:07Z")
        val over = seen.copy(completionHeldBackgroundWork = false)
        val steps = run(0L to listOf(thread("a", "running")), 1_000L to listOf(denied), 6_000L to listOf(denied), 7_000L to listOf(seen))
        assertEquals(listOf("a" to Input), steps[2].kinds())
        assertEquals("seen, its held work runs again", Running, steps[3].track.phases?.get("a")); assertEquals(setOf("a"), steps[3].clear)

        val offline = agentAlertStep(steps[3].track, env, false, false, listOf(seen), 8_000).track
        val reconnected = agentAlertStep(offline, env, true, true, listOf(seen), 9_000).track
        for (start in listOf(steps[3].track, reconnected)) {
            val ended = run(10_000L to listOf(over), 15_000L to listOf(over), 16_000L to listOf(over), start = start)
            assertEquals(emptyList<Any>(), ended.flatMap { it.kinds() })
            // The next run is news again.
            val next = over.copy(latestRunId = "r2", latestRunCompletedAt = "1970-01-01T00:00:20Z", latestRunPermissionDenied = false)
            assertEquals(listOf("a" to Finished), run(20_000L to listOf(next), 25_000L to listOf(next), start = ended.last().track).flatMap { it.kinds() })
        }
    }

    @Test fun aSideChatAnnouncesItsResultButNotItsWaits() {
        fun side(status: String, request: String? = null) = thread("side", status).copy(
            parentThreadId = "parent", relationshipToParent = "fork", sideChat = true, pendingRequestKind = request,
            activeRunId = "r".takeIf { status == "running" },
        )
        fun after(row: ThreadSummary, before: ThreadSummary = side("running")): List<Pair<String, AgentAlertKind>> {
            val first = agentAlertStep(baseline(listOf(before)), env, true, true, listOf(row), 1_000)
            val due = agentAlertStep(first.track, env, true, true, listOf(row), 1_000 + AGENT_COMPLETION_CONFIRM_MS)
            return first.kinds() + due.kinds()
        }
        assertEquals(listOf("side" to AgentAlertKind.Finished), after(side("completed")))
        assertEquals(listOf("side" to AgentAlertKind.Failed), after(side("failed")))
        assertEquals(emptyList<Any>(), after(side("completed").copy(archivedAt = "2026-12-01T00:00:00Z")))
        assertEquals(emptyList<Any>(), after(side("running")))
        assertEquals(emptyList<Any>(), after(side("running", request = "command")))
        // Seen waiting on a card at the baseline, it still counts as having worked.
        assertEquals(listOf("side" to AgentAlertKind.Finished), after(side("completed"), before = side("running", request = "command")))
        // Lists and widgets still leave side chats out.
        assertNull(phase(side("completed")))
    }

    @Test fun firstFreshSnapshotIsAdoptedSilently() {
        val rows = listOf(thread("a", "running"), thread("b").copy(pendingRequestKind = "approval"), thread("c", "completed"))
        val step = agentAlertStep(AgentAlertTrack(), env, connected = true, fresh = true, threads = rows, now = 0)
        assertEquals(emptyList<AgentAlert>(), step.alerts)
        assertEquals(mapOf("a" to Running, "b" to WaitingForApproval, "c" to Completed), step.track.phases)
        // Waiting on its own request means a run is active: eligible for a later terminal alert.
        assertEquals(setOf("a", "b"), step.track.worked)
        assertEquals(env, step.track.environmentId)
        // Already waiting at adoption does not alert later either.
        assertEquals(emptyList<AgentAlert>(), agentAlertStep(step.track, env, true, true, rows, 1).alerts)
    }

    @Test fun staleSnapshotBeforeAdoptionDoesNothing() {
        val track = AgentAlertTrack(env)
        val step = agentAlertStep(track, env, connected = true, fresh = false, threads = listOf(thread("a").copy(pendingRequestKind = "approval")), now = 0)
        assertEquals(AgentAlertStep(track), step)
    }

    @Test fun moveIntoAttentionAlertsOnce() {
        val idle = thread("a")
        val approval = idle.copy(pendingRequestKind = "approval")
        val steps = run(1L to listOf(approval), 2L to listOf(approval), 3L to listOf(idle), 4L to listOf(approval))
        assertEquals(AgentAlert(env, "a", Approval, "Title a", "p"), steps[0].alerts.single())
        assertEquals(emptySet<String>(), steps[0].clear)
        assertEquals(emptyList<Any>(), steps[1].kinds()); assertEquals(emptySet<String>(), steps[1].clear)
        assertEquals(setOf("a"), steps[2].clear)
        assertEquals(listOf("a" to Approval), steps[3].kinds())
    }

    @Test fun attentionKindOrRequestChangeReplacesTheAlert() {
        val idle = thread("a", "running")
        val a = idle.copy(pendingRequestKind = "approval", pendingRequestId = "r1")
        val steps = run(
            0L to listOf(idle), 1L to listOf(a), 2L to listOf(a), 3L to listOf(a.copy(pendingRequestId = "r2")),
            4L to listOf(a.copy(pendingRequestKind = "user_input", pendingRequestId = "r2")),
            // Absent id falls back to kind only.
            5L to listOf(a.copy(pendingRequestKind = "user_input", pendingRequestId = null)),
        )
        assertEquals(listOf("a" to Approval), steps[1].kinds())
        assertEquals(emptyList<Any>(), steps[2].kinds()); assertEquals(emptySet<String>(), steps[2].clear)
        assertEquals(listOf("a" to Approval), steps[3].kinds()); assertEquals(setOf("a"), steps[3].clear)
        assertEquals(listOf("a" to Input), steps[4].kinds()); assertEquals(setOf("a"), steps[4].clear)
        assertEquals(emptyList<Any>(), steps[5].kinds()); assertEquals(emptySet<String>(), steps[5].clear)
    }

    @Test fun childRequestChangeWithoutGapReplacesTheAlert() {
        val parent = thread("parent", "running")
        val steps = run(
            0L to listOf(parent), 1L to listOf(parent, child("c", "parent").copy(pendingRequestId = "A")),
            2L to listOf(parent, child("c", "parent").copy(pendingRequestId = "A")),
            3L to listOf(parent, child("c", "parent").copy(pendingRequestId = "B")),
        )
        assertEquals(listOf("parent" to Approval), steps[1].kinds())
        assertEquals(emptyList<Any>(), steps[2].kinds())
        assertEquals(listOf("parent" to Approval), steps[3].kinds()); assertEquals(setOf("parent"), steps[3].clear)
    }

    @Test fun childRequestAlertsOnParent() {
        val parent = thread("parent", "running")
        val steps = run(1L to listOf(parent), 2L to listOf(parent, child("c", "parent")), 3L to listOf(parent, child("c", "parent", kind = null)))
        assertEquals(listOf("parent" to Approval), steps[1].kinds())
        assertEquals(setOf("parent"), steps[2].clear)
    }

    @Test fun completionWaitsForConfirmDelay() {
        val running = thread("a", "running"); val done = thread("a", "completed")
        val steps = run(1_000L to listOf(running), 2_000L to listOf(done), 4_000L to listOf(done), 7_000L to listOf(done), 8_000L to listOf(done))
        assertEquals(emptyList<Any>(), steps[1].kinds()); assertEquals(7_000L, steps[1].recheckAtMillis)
        assertEquals(mapOf("a" to 2_000L), steps[1].track.pendingCompletions)
        assertEquals(7_000L, steps[2].recheckAtMillis)
        assertEquals(listOf("a" to Finished), steps[3].kinds()); assertNull(steps[3].recheckAtMillis)
        assertTrue("a" !in steps[3].track.worked)
        assertEquals(emptyList<Any>(), steps[4].kinds())
    }

    @Test fun completionThatResumesBeforeConfirmIsDropped() {
        val running = thread("a", "running"); val done = thread("a", "completed")
        val steps = run(0L to listOf(running), 1_000L to listOf(done), 2_000L to listOf(running), 7_000L to listOf(running), 8_000L to listOf(done), 13_000L to listOf(done))
        assertEquals(emptyMap<String, Long>(), steps[2].track.pendingCompletions)
        assertNull(steps[3].recheckAtMillis)
        assertEquals(13_000L, steps[4].recheckAtMillis)
        assertEquals(listOf("a" to Finished), steps[5].kinds())
    }

    @Test fun terminalAlertsNeedWorkSinceBaseline() {
        // Completed or failed without being seen working stays silent.
        val steps = run(0L to listOf(thread("a", "idle"), thread("b", "idle")), 1L to listOf(thread("a", "completed"), thread("b", "failed")), 10_000L to listOf(thread("a", "completed"), thread("b", "failed")))
        assertEquals(emptyList<Any>(), steps[1].kinds() + steps[2].kinds())
    }

    @Test fun failureAlertsImmediatelyAndOnce() {
        val steps = run(0L to listOf(thread("a", "starting")), 1L to listOf(thread("a", "failed")), 2L to listOf(thread("a", "failed")), 10_000L to listOf(thread("a", "completed")))
        assertEquals(listOf("a" to Failed), steps[1].kinds())
        assertEquals(emptyList<Any>(), steps[2].kinds()); assertEquals(emptySet<String>(), steps[2].clear)
        // Failed -> Completed without new work: the failure clears, no Finished.
        assertEquals(emptyList<Any>(), steps[3].kinds()); assertEquals(setOf("a"), steps[3].clear)
    }

    @Test fun failureDuringUnconfirmedCompletionAlertsFailed() {
        val steps = run(0L to listOf(thread("a", "running")), 1L to listOf(thread("a", "completed")), 2L to listOf(thread("a", "failed")))
        assertEquals(listOf("a" to Failed), steps[2].kinds())
        assertEquals(emptyMap<String, Long>(), steps[2].track.pendingCompletions)
    }

    @Test fun newRunClearsFinishedAndAlertsAgainLater() {
        val running = thread("a", "running"); val done = thread("a", "completed")
        val steps = run(0L to listOf(running), 1L to listOf(done), 6_000L to listOf(done), 7_000L to listOf(running), 8_000L to listOf(done), 13_000L to listOf(done))
        assertEquals(listOf("a" to Finished), steps[2].kinds())
        assertEquals(setOf("a"), steps[3].clear)
        assertEquals(listOf("a" to Finished), steps[5].kinds())
    }

    @Test fun newAlertAlsoClearsTheOldOne() {
        val running = thread("a", "running"); val done = thread("a", "completed")
        val steps = run(0L to listOf(running), 1L to listOf(done), 6_000L to listOf(done), 7_000L to listOf(done.copy(pendingRequestKind = "approval")))
        assertEquals(listOf("a" to Approval), steps[3].kinds())
        assertEquals(setOf("a"), steps[3].clear)
        assertEquals(mapOf("a" to Approval), steps[3].track.alerted)
        // Approval -> Failed: the approval is cancelled even if the driver then drops the Failed post.
        val failed = agentAlertStep(steps[3].track, env, true, true, listOf(thread("a", "failed")), 8_000L)
        assertEquals(listOf("a" to Failed), failed.kinds()); assertEquals(setOf("a"), failed.clear)
    }

    @Test fun attentionAtBaselineMakesTerminalEligible() {
        val waiting = thread("a").copy(pendingRequestKind = "approval")
        val start = baseline(listOf(waiting, thread("b").copy(pendingRequestKind = "user_input")))
        val step = agentAlertStep(start, env, true, true, listOf(thread("a", "failed"), thread("b", "completed")), 1)
        assertEquals(listOf("a" to Failed), step.kinds())
        assertEquals(listOf("b" to Finished), agentAlertStep(step.track, env, true, true, listOf(thread("a", "failed"), thread("b", "completed")), 5_001).kinds())
        // A parent waiting only on its child, with no active run of its own, is not eligible.
        val parent = thread("p", "idle")
        val childOnly = baseline(listOf(parent, child("c", "p")))
        assertTrue("p" !in childOnly.worked)
        assertTrue("p" in baseline(listOf(parent.copy(activityRunStatus = "running"), child("c", "p"))).worked)
    }

    @Test fun settledDuringConfirmWindowAlertsOnceAndIsNeverTracked() {
        val running = thread("a", "running"); val done = thread("a", "completed").copy(latestRunId = "r1")
        val settled = done.copy(settledOverride = "settled")
        val steps = run(0L to listOf(running), 1_000L to listOf(done), 2_000L to listOf(settled), 6_000L to listOf(settled), 7_000L to listOf(settled.copy(title = "x")))
        assertEquals(emptyList<Any>(), steps[2].kinds()); assertEquals(6_000L, steps[2].recheckAtMillis)
        assertEquals(listOf("a" to Finished), steps[3].kinds()); assertNull(steps[3].recheckAtMillis)
        // One-shot: not remembered, so neither a later quiet step nor a later change clears (or repeats) it.
        assertEquals(emptyMap<String, AgentAlertKind>(), steps[3].track.alerted)
        assertEquals(emptyList<Any>(), steps[4].kinds()); assertEquals(emptySet<String>(), steps[4].clear)
        // Hidden by something other than settlement (a queued continuation): dropped.
        val queued = run(0L to listOf(running), 1_000L to listOf(done), 2_000L to listOf(done.copy(status = "queued")), 6_000L to listOf(done.copy(status = "queued")))
        assertEquals(emptyList<Any>(), queued[3].kinds()); assertEquals(emptyMap<String, Long>(), queued[2].track.pendingCompletions)
    }

    @Test fun staleRowsAfterAdoptionHoldEverything() {
        val running = thread("a", "running"); val done = thread("a", "completed")
        val pending = run(0L to listOf(running), 1_000L to listOf(done)).last().track
        val stale = agentAlertStep(pending, env, connected = true, fresh = false, threads = listOf(done.copy(pendingRequestKind = "approval")), now = 7_000L)
        assertEquals(pending, stale.track); assertEquals(emptyList<AgentAlert>(), stale.alerts); assertEquals(emptySet<String>(), stale.clear)
        assertEquals(8_000L, stale.recheckAtMillis)
        assertEquals(6_000L, agentAlertStep(pending, env, true, false, listOf(done), 2_000L).recheckAtMillis)
        assertNull(agentAlertStep(baseline(emptyList()), env, true, false, emptyList(), 0).recheckAtMillis)
        assertEquals(listOf("a" to Finished), agentAlertStep(stale.track, env, true, true, listOf(done), 8_000L).kinds())
    }

    @Test fun differentCompletionRestartsTheWindow() {
        val running = thread("a", "running")
        val first = thread("a", "completed").copy(latestRunId = "r1", latestRunCompletedAt = "2026-11-24T10:00:00Z")
        val second = first.copy(latestRunId = "r2", latestRunCompletedAt = "2026-11-24T10:00:03Z")
        val steps = run(0L to listOf(running), 1_000L to listOf(first), 4_000L to listOf(second), 6_000L to listOf(second), 9_000L to listOf(second),
            start = baseline(emptyList()))
        assertEquals(9_000L, steps[2].recheckAtMillis)
        assertEquals(mapOf("a" to 4_000L), steps[2].track.pendingCompletions)
        // The first completion would have been due at 6 s; the second one restarted the window.
        assertEquals(emptyList<Any>(), steps[3].kinds())
        assertEquals(listOf("a" to Finished), steps[4].kinds())
    }

    @Test fun staleTerminalIsConsumedSilently() {
        val t0 = java.time.Instant.parse("2026-11-24T10:00:00Z").toEpochMilli()
        val running = thread("a", "running"); val failed = thread("a", "failed").copy(latestRunCompletedAt = "2026-11-24T10:00:00Z")
        val old = run(t0 to listOf(running), t0 + 121_000 to listOf(failed), t0 + 122_000 to listOf(failed))
        assertEquals(emptyList<Any>(), old[1].kinds() + old[2].kinds())
        assertTrue("a" !in old[1].track.worked)
        val fresh = run(t0 to listOf(running), t0 + 120_000 to listOf(failed))
        assertEquals(listOf("a" to Failed), fresh[1].kinds())
        val done = thread("a", "completed").copy(latestRunCompletedAt = "2026-11-24T10:00:00Z")
        val late = run(t0 to listOf(running), t0 + 118_000 to listOf(done), t0 + 123_000 to listOf(done), t0 + 130_000 to listOf(done))
        assertEquals(emptyList<Any>(), late[1].kinds() + late[2].kinds() + late[3].kinds())
        assertNull(late[2].recheckAtMillis)
        // Unreadable completion time: emitted.
        assertEquals(listOf("a" to Failed), run(0L to listOf(running), 1L to listOf(failed.copy(latestRunCompletedAt = "?"))).last().kinds())
    }

    @Test fun alertClearsWhenThreadIsArchivedSettledOrGone() {
        val waiting = thread("a").copy(pendingRequestKind = "approval")
        val failed = thread("b", "failed")
        val start = run(0L to listOf(waiting.copy(pendingRequestKind = null), thread("b", "running")), 1L to listOf(waiting, failed)).last()
        assertEquals(mapOf("a" to Approval, "b" to Failed), start.track.alerted)
        fun next(rows: List<ThreadSummary>) = agentAlertStep(start.track, env, true, true, rows, 2)
        assertEquals(setOf("a"), next(listOf(waiting.copy(archivedAt = "2026-11-24T00:00:00Z"), failed)).clear)
        assertEquals(setOf("b"), next(listOf(waiting, failed.copy(settledOverride = "settled"))).clear)
        assertEquals(setOf("a", "b"), next(emptyList()).clear)
    }

    @Test fun disconnectOrEnvironmentSwitchResetsAndClears() {
        val waiting = thread("a").copy(pendingRequestKind = "approval", pendingRequestId = "r1")
        val alerted = run(0L to listOf(thread("a")), 1L to listOf(waiting)).last().track
        // A blip on the same machine forgets the baseline but keeps the posted alert.
        val offline = agentAlertStep(alerted, env, connected = false, fresh = true, threads = listOf(waiting), now = 2)
        assertNull(offline.track.phases); assertEquals(emptySet<String>(), offline.track.worked)
        assertEquals(mapOf("a" to Approval), offline.track.alerted)
        assertEquals(emptySet<String>(), offline.clear); assertEquals(emptyList<AgentAlert>(), offline.alerts)
        // The reconnect's stale cache does nothing.
        assertEquals(AgentAlertStep(offline.track), agentAlertStep(offline.track, env, true, false, listOf(waiting), 3))
        // Still pending after reconnect: neither cleared nor re-alerted, now or on the next observation.
        val readopted = agentAlertStep(offline.track, env, true, true, listOf(waiting), 4)
        assertEquals(emptyList<AgentAlert>(), readopted.alerts); assertEquals(emptySet<String>(), readopted.clear)
        assertEquals(mapOf("a" to WaitingForApproval), readopted.track.phases); assertEquals(mapOf("a" to Approval), readopted.track.alerted)
        val after = agentAlertStep(readopted.track, env, true, true, listOf(waiting), 5)
        assertEquals(emptyList<AgentAlert>(), after.alerts); assertEquals(emptySet<String>(), after.clear)
        // Answered while offline: cleared at adoption, silently.
        val answered = agentAlertStep(offline.track, env, true, true, listOf(thread("a")), 4)
        assertEquals(emptyList<AgentAlert>(), answered.alerts); assertEquals(setOf("a"), answered.clear)
        assertEquals(emptyMap<String, AgentAlertKind>(), answered.track.alerted)
        // Another request of the same kind while offline: the old alert is stale, and the new one is baseline.
        val replaced = agentAlertStep(offline.track, env, true, true, listOf(waiting.copy(pendingRequestId = "r2")), 4)
        assertEquals(setOf("a"), replaced.clear); assertEquals(emptyList<AgentAlert>(), replaced.alerts)

        val switched = agentAlertStep(alerted, "other", connected = true, fresh = false, threads = listOf(waiting), now = 2)
        assertEquals(AgentAlertTrack("other"), switched.track); assertEquals(setOf("a"), switched.clear)
        val switchedFresh = agentAlertStep(alerted, "other", connected = true, fresh = true, threads = listOf(waiting), now = 2)
        assertEquals(emptyList<AgentAlert>(), switchedFresh.alerts); assertEquals(setOf("a"), switchedFresh.clear)
        assertEquals(mapOf("a" to WaitingForApproval), switchedFresh.track.phases)
        assertEquals(AgentAlertTrack(null), agentAlertStep(alerted, null, true, true, listOf(waiting), 2).track)
    }

    @Test fun alertsFollowThreadListOrderAndRecheckIsEarliestDue() {
        val rows0 = listOf(thread("x", "running"), thread("y"), thread("z", "running"))
        val rows1 = listOf(thread("z", "completed"), thread("y").copy(pendingRequestKind = "user_input"), thread("x", "failed"))
        val rows2 = listOf(thread("z", "completed"), thread("y").copy(pendingRequestKind = "user_input"), thread("x", "failed"), thread("w", "running"))
        val steps = run(0L to rows0, 1_000L to rows1, 2_000L to rows2)
        assertEquals(listOf("y" to Input, "x" to Failed), steps[1].kinds())
        assertEquals(6_000L, steps[1].recheckAtMillis)
        assertEquals(6_000L, steps[2].recheckAtMillis)
    }

    @Test fun unknownStatusesAndUnlistedRowsAreTolerated() {
        val rows = listOf(thread("a", "warp_speed"), child("c", "a", kind = null).copy(status = "?"), thread("a", "running"))
        val step = run(0L to rows).single()
        assertEquals(emptyList<AgentAlert>(), step.alerts)
        assertEquals(mapOf<String, AwarenessPhase>(), step.track.phases)
    }

    @Test fun aFinishedAlertKeptAcrossAReconnectIsClearedWhenAnotherRunFinishedMeanwhile() {
        val t0 = java.time.Instant.parse("2026-11-24T10:00:00Z").toEpochMilli()
        val running = thread("a", "running").copy(latestRunId = "A")
        val doneA = thread("a", "completed").copy(latestRunId = "A", latestRunCompletedAt = "2026-11-24T10:00:00Z")
        val doneB = doneA.copy(latestRunId = "B", latestRunCompletedAt = "2026-11-24T10:01:00Z")
        val alerted = run(t0 to listOf(running), t0 + 1_000 to listOf(doneA), t0 + 6_000 to listOf(doneA))
        assertEquals(listOf("a" to Finished), alerted.last().kinds())
        val offline = agentAlertStep(alerted.last().track, env, connected = false, fresh = false, threads = listOf(doneA), now = t0 + 7_000).track
        // Run B finished while offline: run A's alert no longer applies, and adoption posts nothing new.
        val other = agentAlertStep(offline, env, true, true, listOf(doneB), t0 + 70_000)
        assertEquals(setOf("a"), other.clear); assertEquals(emptyList<AgentAlert>(), other.alerts)
        assertEquals(emptyMap<String, AgentAlertKind>(), other.track.alerted)
        // Still run A: kept.
        val same = agentAlertStep(offline, env, true, true, listOf(doneA), t0 + 70_000)
        assertEquals(emptySet<String>(), same.clear); assertEquals(mapOf("a" to Finished), same.track.alerted)
        // Run B replacing run A between two live observations also clears it.
        val live = agentAlertStep(same.track, env, true, true, listOf(doneB.copy(latestRunCompletedAt = "2026-11-24T10:00:00Z")), t0 + 71_000)
        assertEquals(setOf("a"), live.clear)
    }

    @Test fun anAnsweredNewerChildRequestDoesNotReAlertTheOlderOne() {
        val parent = thread("parent", "running")
        val a = child("ca", "parent", updatedAt = "2026-11-24T10:00:00Z").copy(pendingRequestId = "A")
        val b = child("cb", "parent", updatedAt = "2026-11-24T10:00:05Z").copy(pendingRequestId = "B")
        val steps = run(
            0L to listOf(parent), 1L to listOf(parent, a), 2L to listOf(parent, a, b),
            // B answered: A decides again, already alerted, same kind as the posted alert.
            3L to listOf(parent, a), 4L to listOf(parent, a),
        )
        assertEquals(listOf("parent" to Approval), steps[1].kinds())
        assertEquals(listOf("parent" to Approval), steps[2].kinds())
        assertEquals(emptyList<Any>(), steps[3].kinds()); assertEquals(emptySet<String>(), steps[3].clear)
        assertEquals(mapOf("parent" to Approval), steps[3].track.alerted)
        assertEquals(emptyList<Any>(), steps[4].kinds()); assertEquals(emptySet<String>(), steps[4].clear)
        assertEquals(mapOf("parent" to setOf("A")), steps[3].track.alertedRequests)
        // A answered too: the alert clears and nothing is remembered.
        val done = agentAlertStep(steps[4].track, env, true, true, listOf(parent), 5)
        assertEquals(setOf("parent"), done.clear); assertEquals(emptyMap<String, Set<String>>(), done.track.alertedRequests)
        // A different kind than the posted one still alerts.
        val input = child("ci", "parent", kind = "user_input", updatedAt = "2026-11-24T10:00:00Z").copy(pendingRequestId = "I", pendingRequestUserOnly = true)
        val mixed = run(0L to listOf(parent), 1L to listOf(parent, input), 2L to listOf(parent, input, b), 3L to listOf(parent, input))
        assertEquals(listOf("parent" to Input), mixed[1].kinds())
        assertEquals(listOf("parent" to Approval), mixed[2].kinds())
        assertEquals(listOf("parent" to Input), mixed[3].kinds()); assertEquals(setOf("parent"), mixed[3].clear)
    }

    @Test fun aRunThatStartsAndEndsBetweenTwoObservationsAlerts() {
        val t0 = java.time.Instant.parse("2026-11-24T10:00:00Z").toEpochMilli()
        val idle = thread("a", "idle").copy(latestRunId = "r0", latestRunCompletedAt = "2026-11-24T09:00:00Z")
        val failed = thread("a", "failed").copy(latestRunId = "r1", latestRunCompletedAt = "2026-11-24T10:00:00Z")
        assertEquals(listOf("a" to Failed), run(t0 to listOf(idle), t0 + 1_000 to listOf(failed), start = baseline(listOf(idle))).last().kinds())
        val done = thread("a", "completed").copy(latestRunId = "r1", latestRunCompletedAt = "2026-11-24T10:00:00Z")
        val steps = run(t0 to listOf(idle), t0 + 1_000 to listOf(done), t0 + 6_000 to listOf(done), t0 + 7_000 to listOf(done), start = baseline(listOf(idle)))
        assertEquals(emptyList<Any>(), steps[1].kinds()); assertEquals(t0 + 6_000, steps[1].recheckAtMillis)
        assertEquals(listOf("a" to Finished), steps[2].kinds())
        assertEquals(emptyList<Any>(), steps[3].kinds())
        // Completed -> another completed run in one update: a newer completion time of the same thread.
        val again = done.copy(latestRunId = "r2", latestRunCompletedAt = "2026-11-24T10:00:30Z")
        val next = run(t0 + 31_000 to listOf(again), t0 + 36_000 to listOf(again), start = steps[3].track)
        // The earlier run's alert no longer applies at once; the new completion alerts once confirmed.
        assertEquals(setOf("a"), next[0].clear); assertEquals(emptyList<Any>(), next[0].kinds())
        assertEquals(listOf("a" to Finished), next[1].kinds())
        // Same run id, completion time newly set (the run never showed as working).
        val sameRun = thread("a", "idle").copy(latestRunId = "r1")
        assertEquals(listOf("a" to Failed), run(t0 + 1_000 to listOf(failed), start = baseline(listOf(sameRun))).last().kinds())
        // Already terminal at adoption, or an old completion: silent.
        assertEquals(emptyList<Any>(), run(t0 to listOf(failed), t0 + 1_000 to listOf(failed), start = baseline(listOf(failed))).flatMap { it.kinds() })
        val old = failed.copy(latestRunCompletedAt = "2026-11-24T09:50:00Z")
        assertEquals(emptyList<Any>(), run(t0 to listOf(old), start = baseline(listOf(idle))).flatMap { it.kinds() })
        // A thread with no earlier observation is not eligible either.
        assertEquals(emptyList<Any>(), run(t0 to listOf(failed)).flatMap { it.kinds() })
    }

    @Test fun backgroundWorkNeedsUserActionShowsInputAndFollowsPrecedence() {
        val parent = thread("parent", status = "completed").copy(completionHeldBackgroundWork = true)
        assertEquals(Running, phase(parent))
        val waiting = parent.copy(backgroundWorkNeedsUserAction = true, backgroundWorkUserWaitId = "background:login")
        assertEquals(WaitingForInput, phase(waiting))
        // Own approval (including V2 kinds) outranks background work; own user_input and auth_refresh yield Input.
        for (kind in listOf("approval", "command", "file-read", "file-change", "mcp-elicitation", "permission", "dynamic_tool_call")) {
            assertEquals(kind, WaitingForApproval, phase(waiting.copy(pendingRequestKind = kind)))
        }
        assertEquals(WaitingForInput, phase(waiting.copy(pendingRequestKind = "user_input")))
        assertEquals(WaitingForInput, phase(waiting.copy(pendingRequestKind = "auth_refresh")))
        assertEquals(WaitingForInput, phase(waiting, listOf(child("c", "parent"))))
    }

    @Test fun subagentAndSideChatBackgroundWaitsSkipLiveRunGateAndIgnoreSideChatCards() {
        val parent = thread("parent", status = "completed").copy(completionHeldBackgroundWork = true)
        val finishedSubagent = ThreadSummary(
            "child", "p", "child", status = "completed", activityRunStatus = null,
            parentThreadId = "parent", relationshipToParent = "subagent", creationSource = "mcp",
            backgroundWorkNeedsUserAction = true, backgroundWorkUserWaitId = "background:login",
        )
        assertEquals(WaitingForInput, phase(parent, listOf(finishedSubagent)))
        // Live subagent with a non-userOnly user_input card still reaches its parent via its background wait.
        assertEquals(
            WaitingForInput,
            phase(parent, listOf(finishedSubagent.copy(activityRunStatus = "running", pendingRequestKind = "user_input", pendingRequestUserOnly = false))),
        )
        // Multi-hop subagent and side-chat chains roll up background waits to the top-level parent.
        val midSubagent = child("mid", "parent", kind = null)
        assertEquals(WaitingForInput, phase(parent, listOf(midSubagent, finishedSubagent.copy(parentThreadId = "mid"))))
        val sideMid = ThreadSummary("side-mid", "p", "side", parentThreadId = "parent", relationshipToParent = "fork", sideChat = true)
        assertEquals(WaitingForInput, phase(parent, listOf(sideMid, finishedSubagent.copy(parentThreadId = "side-mid"))))
        // Provider-native subagents ask on their parent directly and remain skipped.
        assertEquals(Running, phase(parent, listOf(finishedSubagent.copy(creationSource = "provider"))))
        // Side-chat background waits reach their parent even without a live run, but side-chat cards do not.
        val sideChat = ThreadSummary(
            "side", "p", "side", status = "completed", activityRunStatus = null,
            parentThreadId = "parent", relationshipToParent = "fork", sideChat = true, creationSource = "web",
        )
        assertEquals(
            WaitingForInput,
            phase(parent, listOf(sideChat.copy(backgroundWorkNeedsUserAction = true, backgroundWorkUserWaitId = "background:login"))),
        )
        assertEquals(
            Running,
            phase(parent, listOf(sideChat.copy(activityRunStatus = "running", pendingRequestKind = "command", pendingRequestId = "side-card"))),
        )
    }

    @Test fun backgroundWaitAlertsOnceAcrossRosterChurnAndReAlertsOnRemark() {
        val parent = thread("parent", status = "completed").copy(completionHeldBackgroundWork = true)
        val finishedChild = ThreadSummary(
            "c", "p", "child", status = "completed", activityRunStatus = null,
            parentThreadId = "parent", relationshipToParent = "subagent", creationSource = "mcp",
            updatedAt = "2026-09-04T12:00:00.000Z",
        )
        val firstWait = finishedChild.copy(backgroundWorkNeedsUserAction = true, backgroundWorkUserWaitId = "background:login")
        // Roster churn on the same wait (same wait id, newer updatedAt) does not alert again.
        val churn = firstWait.copy(updatedAt = "2026-09-04T12:01:00.000Z")
        // A newer mark produces a new wait id and alerts again.
        val reMarked = firstWait.copy(
            backgroundWorkUserActionAt = "2026-09-04T12:00:20.000Z",
            backgroundWorkUserWaitId = "background:dev@2026-09-04T12:00:20.000Z",
            updatedAt = "2026-09-04T12:02:00.000Z",
        )
        val steps = run(
            0L to listOf(parent, finishedChild),
            1L to listOf(parent, firstWait),
            2L to listOf(parent, churn),
            3L to listOf(parent, reMarked),
            4L to listOf(parent, finishedChild),
        )
        assertEquals(listOf("parent" to Input), steps[1].kinds())
        assertEquals(emptyList<Any>(), steps[2].kinds()); assertEquals(emptySet<String>(), steps[2].clear)
        assertEquals(listOf("parent" to Input), steps[3].kinds()); assertEquals(setOf("parent"), steps[3].clear)
        assertEquals(emptyList<Any>(), steps[4].kinds()); assertEquals(setOf("parent"), steps[4].clear)
    }

    @Test fun topLevelBackgroundWaitRemarkAlertsAgainAndOlderChildWaitDoesNotRealert() {
        val working = thread("a", status = "completed").copy(completionHeldBackgroundWork = true)
        val first = working.copy(
            backgroundWorkNeedsUserAction = true,
            backgroundWorkUserActionAt = "2026-09-04T12:00:10.000Z",
            backgroundWorkUserWaitId = "background:login@2026-09-04T12:00:10.000Z",
        )
        val second = first.copy(
            backgroundWorkUserActionAt = "2026-09-04T12:00:20.000Z",
            backgroundWorkUserWaitId = "background:login@2026-09-04T12:00:20.000Z",
        )
        val steps = run(
            0L to listOf(working),
            1L to listOf(first),
            2L to listOf(first),
            3L to listOf(second),
            4L to listOf(working),
        )
        assertEquals(listOf("a" to Input), steps[1].kinds())
        assertEquals(emptyList<Any>(), steps[2].kinds())
        assertEquals(listOf("a" to Input), steps[3].kinds()); assertEquals(setOf("a"), steps[3].clear)
        assertEquals(setOf("a"), steps[4].clear)

        // Older subagent background wait does not re-alert after a newer child input request is answered.
        val parent = thread("p", "running")
        val olderBg = child("ca", "p", kind = null, updatedAt = "2026-11-24T10:00:00Z").copy(
            activityRunStatus = null,
            backgroundWorkNeedsUserAction = true,
            backgroundWorkUserWaitId = "background:login@2026-11-24T10:00:00Z",
        )
        val newerInput = child("cb", "p", kind = "user_input", updatedAt = "2026-11-24T10:00:05Z")
            .copy(pendingRequestId = "Q", pendingRequestUserOnly = true)
        val childSteps = run(
            0L to listOf(parent),
            1L to listOf(parent, olderBg),
            2L to listOf(parent, olderBg, newerInput),
            3L to listOf(parent, olderBg),
        )
        assertEquals(listOf("p" to Input), childSteps[1].kinds())
        assertEquals(listOf("p" to Input), childSteps[2].kinds())
        assertEquals(emptyList<Any>(), childSteps[3].kinds()); assertEquals(emptySet<String>(), childSteps[3].clear)
    }

    private fun at(seconds: Int) = "1970-01-01T00:00:%02dZ".format(seconds)
    private val captain = thread("c", "completed").copy(captain = ThreadCaptain(at(0)), latestRunId = "r1", latestRunCompletedAt = at(1))
    /** A captain's thread that asked without waiting and ended its run. */
    private val question = child("w", "c", kind = "user_input").copy(status = "completed", activityRunStatus = null,
        pendingRequestId = "Q", pendingRequestBlocking = false, pendingRequestCreatedAt = at(5))

    @Test fun aCaptainThreadsOpenQuestionIsTheCaptainsUntilItsTurnEnds() {
        fun phaseWith(parent: ThreadSummary, row: ThreadSummary = question) = threadAwareness(parent, listOf(parent, row), 0)
        // Not woken yet: the captain can still answer.
        assertEquals(Completed, phaseWith(captain))
        assertEquals(Running, phaseWith(captain.copy(status = "running", activityRunStatus = "running")))
        assertNull(phaseWith(captain.copy(status = "queued")))
        // Its turn ended after the question and left it open.
        val left = captain.copy(latestRunId = "r2", latestRunCompletedAt = at(9))
        assertEquals(WaitingForInput, phaseWith(left))
        // A live run's question counts as well; a blocking one whose run ended is gone.
        assertEquals(WaitingForInput, phaseWith(left, question.copy(status = "running", activityRunStatus = "running", pendingRequestBlocking = null)))
        assertEquals(Completed, phaseWith(left, question.copy(pendingRequestBlocking = null)))
        // A card only the user can answer is theirs at once.
        assertEquals(WaitingForInput, phaseWith(captain, question.copy(pendingRequestUserOnly = true)))
        // Only a captain's threads ask this way.
        assertEquals(Completed, phaseWith(left.copy(captain = null)))
        assertEquals(Completed, phaseWith(left, question.copy(pendingRequestKind = null)))
    }

    @Test fun aQuestionTheCaptainLeftAlertsOnceAndStaysTheUsers() {
        val left = captain.copy(latestRunId = "r2", latestRunCompletedAt = at(9))
        val waking = captain.copy(status = "running", activityRunStatus = "running")
        val again = left.copy(status = "running", activityRunStatus = "running")
        val done = left.copy(latestRunId = "r3", latestRunCompletedAt = at(20))
        val steps = run(6_000L to listOf(waking, question), 9_000L to listOf(left, question), 12_000L to listOf(again, question),
            20_000L to listOf(done, question), 26_000L to listOf(done, question), start = baseline(listOf(captain)))
        assertEquals(listOf(emptyList(), listOf("c" to Input), emptyList(), emptyList(), emptyList()), steps.map { it.kinds() })
        assertEquals(emptyList<Set<String>>(), steps.map { it.clear }.filter { it.isNotEmpty() })
        // Answered: the alert is withdrawn.
        val answered = run(30_000L to listOf(done, question.copy(pendingRequestKind = null, pendingRequestId = null)), start = steps.last().track).single()
        assertEquals(setOf("c"), answered.clear)
    }

    @Test fun aWorkerReportThatWakesACaptainDoesNotAlert() {
        // The server marks a captain's run quiet unless it messaged the user.
        val woken = captain.copy(status = "running", activityRunStatus = "running", latestRunId = "r2", latestRunCompletedAt = null)
        val quiet = captain.copy(latestRunId = "r2", latestRunCompletedAt = at(8), latestRunQuiet = true, lastResultAt = at(1), lastVisitedAt = at(2))
        val steps = run(5_000L to listOf(woken), 8_000L to listOf(quiet), 14_000L to listOf(quiet), start = baseline(listOf(captain)))
        assertEquals(emptyList<Any>(), steps.flatMap { it.kinds() })
        assertFalse(quiet.hasUnseenCompletion())
    }

    private val reply = captain.copy(latestRunId = "r2", latestRunCompletedAt = at(8))
    private val told = captain.copy(status = "running", activityRunStatus = "running", latestRunCompletedAt = at(1))
    private fun wake(run: String) = captain.copy(status = "running", activityRunStatus = "running", latestRunId = run, latestRunCompletedAt = null)
    private fun quiet(run: String, ended: Int) = captain.copy(latestRunId = run, latestRunCompletedAt = at(ended), latestRunQuiet = true, lastResultAt = at(8))

    @Test fun aCaptainsFinishedAlertOutlivesTheWakeAfterIt() {
        val steps = run(8_000L to listOf(reply), 13_000L to listOf(reply), 20_000L to listOf(wake("r3")),
            25_000L to listOf(quiet("r3", 24)), 30_000L to listOf(quiet("r3", 24)), start = baseline(listOf(told)))
        assertEquals(listOf("c" to Finished), steps.flatMap { it.kinds() })
        assertEquals(emptyList<String>(), steps.flatMap { it.clear })
        // A reconnect in the middle of the wake keeps it too.
        val lost = agentAlertStep(steps[2].track, env, false, false, emptyList(), 21_000).track
        val back = agentAlertStep(lost, env, true, true, listOf(wake("r3")), 22_000)
        assertEquals(emptySet<String>(), back.clear)
    }

    @Test fun aCaptainWokenInsideTheConfirmWindowStillAlerts() {
        val steps = run(8_000L to listOf(reply), 9_000L to listOf(wake("r3")), 11_000L to listOf(quiet("r3", 11)),
            13_000L to listOf(quiet("r3", 11)), 20_000L to listOf(wake("r4")), 30_000L to listOf(quiet("r4", 29)),
            start = baseline(listOf(told)))
        assertEquals(listOf(emptyList(), emptyList(), emptyList(), listOf("c" to Finished), emptyList(), emptyList()), steps.map { it.kinds() })
        assertEquals(13_000L, steps[2].recheckAtMillis)
        assertEquals(emptyList<String>(), steps.flatMap { it.clear })
    }

    @Test fun aCaptainsAlertClearsWhenReadAnsweredSettledOrNoLongerACaptain() {
        val posted = run(8_000L to listOf(reply), 13_000L to listOf(reply), start = baseline(listOf(told))).last().track
        val woken = wake("r3")
        listOf(
            woken.copy(lastVisitedAt = at(15)), woken.copy(latestUserAuthoredMessageAt = at(15)), reply.copy(lastVisitedAt = at(15)),
            quiet("r3", 14).copy(settledOverride = "settled"), woken.copy(archived = true), woken.copy(deletedAt = at(15)), woken.copy(captain = null),
        ).forEach { row -> assertEquals(row.toString(), setOf("c"), run(20_000L to listOf(row), start = posted).single().clear) }
        assertEquals(setOf("c"), run(20_000L to emptyList(), start = posted).single().clear)
        // Read inside the window: nothing is posted for the earlier result.
        val held = run(8_000L to listOf(reply), 13_000L to listOf(woken.copy(lastVisitedAt = at(9))), start = baseline(listOf(told)))
        assertEquals(emptyList<Any>(), held.flatMap { it.kinds() })
    }

    @Test fun aNewerResultFailureOrQuestionReplacesACaptainsAlert() {
        val second = captain.copy(latestRunId = "r4", latestRunCompletedAt = at(30))
        val steps = run(8_000L to listOf(reply), 13_000L to listOf(reply), 20_000L to listOf(wake("r4")), 30_000L to listOf(second),
            35_000L to listOf(second), start = baseline(listOf(told)))
        assertEquals(listOf(emptyList(), listOf("c" to Finished), emptyList(), emptyList(), listOf("c" to Finished)), steps.map { it.kinds() })
        assertEquals(listOf("c"), steps.flatMap { it.clear })
        val posted = steps[1].track
        listOf(
            wake("r3").copy(status = "failed", activityRunStatus = null, latestRunCompletedAt = at(19)) to Failed,
            wake("r3").copy(pendingRequestKind = "user_input", pendingRequestId = "Q") to Input,
        ).forEach { (row, kind) ->
            val step = run(20_000L to listOf(row), start = posted).single()
            assertEquals(listOf("c" to kind), step.kinds())
            assertEquals(setOf("c"), step.clear)
        }
    }

    @Test fun aNonCaptainsFinishedAlertStillEndsWithTheNextRun() {
        val plain = { row: ThreadSummary -> row.copy(captain = null) }
        val posted = run(8_000L to listOf(plain(reply)), 13_000L to listOf(plain(reply)), start = baseline(listOf(plain(told))))
        assertEquals(listOf("c" to Finished), posted.flatMap { it.kinds() })
        assertEquals(setOf("c"), run(20_000L to listOf(plain(wake("r3"))), start = posted.last().track).single().clear)
        val held = run(8_000L to listOf(plain(reply)), 9_000L to listOf(plain(wake("r3"))), 13_000L to listOf(plain(quiet("r3", 11))),
            start = baseline(listOf(plain(told))))
        assertEquals(emptyList<Any>(), held.flatMap { it.kinds() })
    }

    @Test fun anAlertedQuestionStaysTheUsersAcrossADisconnect() {
        val left = captain.copy(latestRunId = "r2", latestRunCompletedAt = at(9))
        val posted = run(9_000L to listOf(left, question), start = baseline(listOf(captain))).single()
        assertEquals(listOf("c" to Input), posted.kinds())
        val lost = agentAlertStep(posted.track, env, false, false, emptyList(), 10_000).track
        val woken = wake("r3")
        val back = agentAlertStep(lost, env, true, true, listOf(woken, question), 11_000)
        assertEquals(emptyList<Any>(), back.kinds()); assertEquals(emptySet<String>(), back.clear)
        val after = run(20_000L to listOf(left, question), start = back.track).single()
        assertEquals(emptyList<Any>(), after.kinds()); assertEquals(emptySet<String>(), after.clear)
    }

    @Test fun anArchivedCaptainNeitherAlertsNorPassesOnQuestions() {
        val archived = captain.copy(latestRunId = "r2", latestRunCompletedAt = at(9), archived = true)
        assertNull(threadAwareness(archived, listOf(archived, question), 0))
        val steps = run(9_000L to listOf(archived, question), 15_000L to listOf(archived, question), start = baseline(listOf(captain)))
        assertEquals(emptyList<Any>(), steps.flatMap { it.kinds() })
    }

    @Test fun backgroundWaitUserWaitIdHelperSelectsNewestAndBreaksTiesByTaskId() {
        val undated = PendingBackgroundTask("alpha", "command", awaited = true, needsUserAction = true)
        val older = PendingBackgroundTask("dev", "command", awaited = true, needsUserAction = true, needsUserActionAt = "2026-09-04T12:00:10.000Z")
        val newer = PendingBackgroundTask("build", "command", awaited = true, needsUserAction = true, needsUserActionAt = "2026-09-04T12:00:20.000Z")
        val tie = PendingBackgroundTask("zeta", "command", awaited = true, needsUserAction = true, needsUserActionAt = "2026-09-04T12:00:20.000Z")
        val ignored = PendingBackgroundTask("zzz", "command", awaited = true, needsUserAction = false, needsUserActionAt = "2026-09-04T12:05:00.000Z")

        assertEquals("background:alpha", backgroundWorkUserWaitId(listOf(undated)))
        assertEquals("background:dev@2026-09-04T12:00:10.000Z", backgroundWorkUserWaitId(listOf(undated, older)))
        assertEquals("background:build@2026-09-04T12:00:20.000Z", backgroundWorkUserWaitId(listOf(older, newer, ignored)))
        assertEquals("background:zeta@2026-09-04T12:00:20.000Z", backgroundWorkUserWaitId(listOf(newer, tie)))
        assertEquals("2026-09-04T12:00:20.000Z", backgroundWorkUserActionAt(listOf(undated, older, newer, ignored)))
        assertNull(backgroundWorkUserActionAt(listOf(undated, ignored)))
        assertNull(backgroundWorkUserWaitId(listOf(ignored)))

        // Blank taskId is ignored, and an unparseable timestamp loses to any valid ISO time regardless of order.
        val blank = PendingBackgroundTask("   ", "command", needsUserAction = true, needsUserActionAt = "2026-09-04T12:05:00.000Z")
        assertFalse(backgroundWorkNeedsUserAction(listOf(blank)))
        assertNull(backgroundWorkUserActionAt(listOf(blank)))
        assertNull(backgroundWorkUserWaitId(listOf(blank)))
        val unparseable = PendingBackgroundTask("bad", "command", needsUserAction = true, needsUserActionAt = "not-a-date")
        assertEquals("background:dev@2026-09-04T12:00:10.000Z", backgroundWorkUserWaitId(listOf(unparseable, older)))
        assertEquals("background:dev@2026-09-04T12:00:10.000Z", backgroundWorkUserWaitId(listOf(older, unparseable)))
        assertEquals("2026-09-04T12:00:10.000Z", backgroundWorkUserActionAt(listOf(unparseable, older)))
        assertEquals("2026-09-04T12:00:10.000Z", backgroundWorkUserActionAt(listOf(older, unparseable)))
    }
}
