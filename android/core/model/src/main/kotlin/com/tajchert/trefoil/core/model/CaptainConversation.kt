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

private fun epochMillis(value: String?): Long? = value?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }

/**
 * T3 `selectCaptainConversation`: everything from before the promotion, and after it only what the user wrote, what the
 * captain said with a message tool, and the rows T3 itself shows the user. Without a [captain], or with an unreadable
 * promotion time, the lists come back as the same instances. A row without a readable time counts as after the promotion.
 */
fun selectCaptainConversation(messages: List<ConversationMessage>, activities: List<ToolActivity>, captain: ThreadCaptain?): CaptainConversation {
    val promotedAt = epochMillis(captain?.promotedAt) ?: return CaptainConversation(messages, activities)
    fun before(time: String?) = epochMillis(time)?.let { it < promotedAt } == true
    return CaptainConversation(
        messages.filter { before(it.itemStartedAt ?: it.createdAt) || (it.role == "user" && it.createdBy == "user") },
        activities.filter { before(it.startedAt ?: it.updatedAt) || it.shownByCaptain() },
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
