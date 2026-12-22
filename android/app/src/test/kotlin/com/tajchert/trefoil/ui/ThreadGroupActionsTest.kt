package com.tajchert.trefoil.ui

import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.session.ThreadWrite
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class ThreadGroupActionsTest {
    private val launch = ThreadGroup("g1", "Launch")
    private fun thread(id: String, pinnedAt: String? = null, pinOrderKey: String? = null) =
        ThreadSummary(id, "p", id, group = launch, pinnedAt = pinnedAt, pinOrderKey = pinOrderKey)

    private fun ids(writes: List<ThreadWrite>) = writes.map { it.target.threadId }
    private fun actions(writes: List<ThreadWrite>) = writes.map { (it as ThreadWrite.Action).action }

    @Test fun snoozedSettledAndArchivedHeadingsDoNotOfferPin() {
        assertNull(groupHeadingMenu("Snoozed", listOf(thread("a"))).pin)
        assertNull(groupHeadingMenu("Settled", listOf(thread("a"))).pin)
        assertEquals("Pin group", groupHeadingMenu("Recent", listOf(thread("a"))).pin)
        assertEquals("Unpin group", groupHeadingMenu("Pinned", listOf(thread("a"))).pin)
        assertEquals("Unpin group", groupHeadingMenu("Needs you", listOf(thread("a", pinnedAt = "2026-09-01T00:00:00Z"))).pin)
        assertEquals(GroupHeadingMenu(null, null, null), groupHeadingMenu("Archived", listOf(thread("a"))))
    }

    @Test fun settleAndSnoozeTurnIntoReopenAndWake() {
        assertEquals("Reopen group", groupHeadingMenu("Settled", listOf(thread("a"))).settle)
        assertEquals("Settle group", groupHeadingMenu("Snoozed", listOf(thread("a"))).settle)
        assertEquals("Wake group", groupHeadingMenu("Snoozed", listOf(thread("a"))).snooze)
        assertEquals("Snooze group…", groupHeadingMenu("Recent", listOf(thread("a"))).snooze)
        assertEquals(listOf(ThreadAction.Unsettle), actions(groupSettleWrites("env", "Settled", listOf(thread("a")))))
        assertEquals(listOf(ThreadAction.Settle), actions(groupSettleWrites("env", "Recent", listOf(thread("a")))))
    }

    @Test fun pinKeepsTheHeadingOrderAboveExistingPins() {
        val members = listOf(thread("a"), thread("b"))
        val other = ThreadSummary("z", "p", "z", pinnedAt = "2026-09-01T00:00:00Z", pinOrderKey = "n")
        val writes = groupPinWrites("env", "Recent", "g1", members, members + other)
        assertEquals(listOf("a", "b"), ids(writes))
        assertEquals(listOf(ThreadAction.Pin, ThreadAction.Pin), actions(writes))
        val keys = writes.map { (it as ThreadWrite.Action).value!! }
        assertTrue(keys[0] < keys[1])
        assertTrue(keys[1] < "n")
    }

    @Test fun unpinInPinnedReachesEveryPinnedMemberOfTheGroup() {
        val shown = thread("a")
        val hidden = thread("b", pinnedAt = "2026-09-01T00:00:00Z")
        val archived = thread("c", pinnedAt = "2026-09-01T00:00:00Z").copy(archivedAt = "2026-09-02T00:00:00Z")
        val writes = groupPinWrites("env", "Pinned", "g1", listOf(shown), listOf(shown, hidden, archived))
        assertEquals(listOf("b"), ids(writes))
        assertEquals(listOf(ThreadAction.Unpin), actions(writes))
    }

    @Test fun oneThreadThatCannotSnoozeKeepsTheGroupTogether() {
        val now = Instant.parse("2026-09-01T00:00:00Z")
        assertNull(groupSnoozeBlocked(listOf(thread("a")), now))
        assertTrue(groupSnoozeBlocked(listOf(thread("a"), thread("b").copy(pendingRequestKind = "command")), now)!!.startsWith("This thread is waiting on you."))
        assertTrue(groupSnoozeBlocked(listOf(thread("a").copy(pendingGuestMessageCount = 1)), now)!!.startsWith("A guest sent"))
        assertTrue(groupSnoozeBlocked(listOf(thread("a").copy(status = "starting")), now)!!.startsWith("This thread is still starting"))
    }

    @Test fun aChildWaitingOnApprovalBlocksTheGroupSnooze() {
        val child = ThreadSummary("c", "p", "c", parentThreadId = "a", relationshipToParent = "subagent", status = "running", pendingRequestKind = "command")
        val members = groupSnoozeMembers(listOf(thread("a"), thread("b"), child), "env", "g1", setOf("a", "b"))
        assertEquals(listOf("a", "b"), members.map { it.id })
        assertTrue(groupSnoozeBlocked(members)!!.startsWith("This thread is waiting on you."))
    }

    @Test fun membersThatLeftTheGroupWhileThePickerWasOpenAreNotSnoozed() {
        val moved = thread("b").copy(group = ThreadGroup("g2", "Other"))
        val archived = thread("c").copy(archivedAt = "2026-09-02T00:00:00Z")
        val members = groupSnoozeMembers(listOf(thread("a"), moved, archived), "env", "g1", setOf("a", "b", "c"))
        assertEquals(listOf("a"), members.map { it.id })
    }
}
