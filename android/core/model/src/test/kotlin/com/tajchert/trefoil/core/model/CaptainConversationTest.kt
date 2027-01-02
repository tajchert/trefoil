package com.tajchert.trefoil.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class CaptainConversationTest {
    private val captain = ThreadCaptain("2026-01-01T10:00:00Z")
    private val before = "2026-01-01T09:59:59.999Z"
    private val after = "2026-01-01T10:00:00Z"

    private fun shown(vararg activities: ToolActivity) = selectCaptainConversation(emptyList(), activities.toList(), captain).activities.map { it.id }
    private fun row(id: String, kind: String, status: String = "completed", at: String? = after) = ToolActivity(id, id, kind = kind, status = status, startedAt = at)

    @Test fun otherThreadsKeepTheSameInstances() {
        val messages = listOf(ConversationMessage("m", "assistant", "Hi", createdAt = after))
        val activities = listOf(row("a", "reasoning"))
        for (role in listOf(null, ThreadCaptain("not a time"))) {
            val shown = selectCaptainConversation(messages, activities, role)
            assertSame(messages, shown.messages); assertSame(activities, shown.activities)
        }
    }

    @Test fun afterThePromotionOnlyTheUsersOwnMessagesStay() {
        fun message(id: String, role: String, createdBy: String?, at: String?) = ConversationMessage(id, role, id, createdAt = at, createdBy = createdBy)
        val messages = listOf(
            message("old-reply", "assistant", null, before), message("old-report", "user", "agent", before),
            message("typed", "user", "user", after), message("report", "user", "agent", after), message("unattributed", "user", null, after),
            message("reply", "assistant", "agent", after), message("no-time", "assistant", null, null),
            // The turn item's time decides, as in T3, not the message's.
            message("queued-before", "assistant", null, before).copy(itemStartedAt = after),
        )
        assertEquals(listOf("old-reply", "old-report", "typed"), selectCaptainConversation(messages, emptyList(), captain).messages.map { it.id })
    }

    @Test fun onlyATimeWrittenAnotherWayIsParsed() {
        val parsed = mutableListOf<String>()
        val promotion = PromotionTime.of("2026-01-01T10:00:00.000Z") { parsed += it; java.time.Instant.parse(it).toEpochMilli() }!!
        parsed.clear()
        assertEquals(listOf(true, false, false, false), listOf("2026-01-01T09:59:59.999Z", "2026-01-01T10:00:00.000Z", "2026-01-01T10:00:00.001Z", null).map(promotion::isAfter))
        assertEquals(emptyList<String>(), parsed)
        val others = listOf("2026-01-01T09:59:59Z", "2026-01-01T10:00:00.5Z", "2026-01-01T10:30:00+01:00")
        assertEquals(listOf(true, false, true), others.map(promotion::isAfter))
        assertEquals(others, parsed)
    }

    @Test fun timesCompareByTheMillisecond() {
        val promotion = PromotionTime.of("2026-01-01T10:00:00.123900Z")!!
        assertEquals(listOf(false, true), listOf("2026-01-01T10:00:00.123400Z", "2026-01-01T10:00:00.122999Z").map(promotion::isAfter))
    }

    @Test fun aRowIsHiddenOnlyWhenItIsLoadedAndTheCaptainLeavesItOut() {
        val messages = listOf(ConversationMessage("report", "user", "x", createdAt = after, createdBy = "agent"), ConversationMessage("typed", "user", "x", createdAt = after, createdBy = "user"))
        val activities = listOf(row("run", "command_execution"), row("old", "command_execution", at = before))
        fun hidden(role: ThreadCaptain?) = listOf("report", "typed", "run", "old", "unloaded").filter { hiddenByCaptain(it, messages, activities, role) }
        assertEquals(listOf("report", "run"), hidden(captain))
        assertEquals(emptyList<String>(), hidden(null))
    }

    @Test fun workIsHiddenOnlyAfterThePromotion() {
        assertEquals(listOf("old"), shown(row("old", "command_execution", at = before), row("new", "command_execution"),
            row("page", "dynamic_tool"), row("plan", "proposed_plan"), row("agent", "subagent"), row("wake", "notification"), row("result", "run_interrupt_result")))
        assertEquals("Without a start the last update counts", listOf("old"),
            shown(row("old", "reasoning", at = null).copy(updatedAt = before), row("new", "reasoning", at = null).copy(updatedAt = after)))
    }

    @Test fun sentMessagesRoleNoticesAndCardsStay() {
        assertEquals(listOf("sent"), shown(row("sent", "dynamic_tool").copy(sentMessage = "Done"), row("tool", "dynamic_tool"),
            row("sending", "dynamic_tool", status = "running").copy(sentMessage = "Done")))
        assertEquals(listOf("turn-item:captain-role:1"), shown(row("turn-item:captain-role:1", "system_notice"),
            row("turn-item:captain-role:2", "system_notice", status = "cancelled"), row("turn-item:other", "system_notice")))
        assertEquals(listOf("moved"), shown(row("moved", "handoff").copy(handoffChangesModel = true), row("same", "handoff")))
        val cards = listOf("error", "feedback_request", "handoff_request", "link_request", "run_interrupt_request", "secret_request")
        assertEquals(cards, shown(*cards.map { row(it, it) }.toTypedArray()))
    }
}
