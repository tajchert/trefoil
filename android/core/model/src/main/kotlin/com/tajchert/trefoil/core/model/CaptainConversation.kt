/* Captain conversation filter adapted from T3 Code (MIT): packages/client-runtime/src/state/captain.ts
 * (isShownByCaptain, selectCaptainConversation) and packages/shared/src/toolOutput.ts (CAPTAIN_ROLE_ITEM_PREFIX).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.core.model

import java.time.Instant

/** What a captain's conversation shows of a thread's rows. */
data class CaptainConversation(val messages: List<ConversationMessage>, val activities: List<ToolActivity>)

private const val CAPTAIN_ROLE_ITEM_PREFIX = "turn-item:captain-role:"

/** Cards only the user can answer, failures, and the user's own Stop: T3 shows these, not the captain. */
private val SHOWN_KINDS = setOf("error", "feedback_request", "handoff_request", "link_request", "run_interrupt_request", "secret_request")

private fun epochMillis(value: String): Long? = runCatching { Instant.parse(value).toEpochMilli() }.getOrNull()

/** The characters up to the milliseconds, in `2026-01-01T10:00:00.000Z`: a finer time is cut there, as [epochMillis] does. */
private const val MILLIS_END = 23

/** The promotion time, compared with every row on each streamed delta: [parse] runs only for a time written another way. */
internal class PromotionTime(private val text: String, private val millis: Long, private val parse: (String) -> Long?) {
    fun isAfter(time: String?): Boolean {
        if (time == null) return false
        // UTC times of one length sort as text.
        if (time.length == text.length && time.endsWith('Z') && text.endsWith('Z')) {
            for (i in 0 until minOf(text.length, MILLIS_END)) if (time[i] != text[i]) return time[i] < text[i]
            return false
        }
        return parse(time)?.let { it < millis } == true
    }

    companion object {
        fun of(text: String?, parse: (String) -> Long? = ::epochMillis): PromotionTime? =
            text?.let { value -> parse(value)?.let { PromotionTime(value, it, parse) } }
    }
}

/**
 * T3 `selectCaptainConversation`: everything from before the promotion, and after it only what the user wrote, what the
 * captain said with a message tool, and the rows T3 itself shows the user. Without a [captain], or with an unreadable
 * promotion time, the lists come back as the same instances. A row without a readable time counts as after the promotion.
 */
fun selectCaptainConversation(messages: List<ConversationMessage>, activities: List<ToolActivity>, captain: ThreadCaptain?): CaptainConversation {
    val promotion = PromotionTime.of(captain?.promotedAt) ?: return CaptainConversation(messages, activities)
    return CaptainConversation(
        messages.filter { promotion.isAfter(it.itemStartedAt ?: it.createdAt) || (it.role == "user" && it.createdBy == "user") },
        activities.filter { promotion.isAfter(it.startedAt ?: it.updatedAt) || it.shownByCaptain() },
    )
}

private fun ToolActivity.shownByCaptain(): Boolean = when (kind) {
    "dynamic_tool" -> status == "completed" && sentMessage != null
    // A move that was undone before the captain heard of it leaves a cancelled marker.
    "system_notice" -> id.startsWith(CAPTAIN_ROLE_ITEM_PREFIX) && status != "cancelled"
    // A lost session is handed to the same model again, which changes nothing for the user.
    "handoff" -> handoffChangesModel
    else -> kind in SHOWN_KINDS
}

/** Whether the row [id] is loaded but [selectCaptainConversation] leaves it out. Never so without a [captain]. */
fun hiddenByCaptain(id: String, messages: List<ConversationMessage>, activities: List<ToolActivity>, captain: ThreadCaptain?): Boolean {
    if (captain == null) return false
    val message = messages.filter { it.id == id }
    val activity = activities.filter { it.id == id }
    if (message.isEmpty() && activity.isEmpty()) return false
    return selectCaptainConversation(message, activity, captain).let { it.messages.isEmpty() && it.activities.isEmpty() }
}
