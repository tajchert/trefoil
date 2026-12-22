/* Group heading actions adapted from T3 Code client-runtime `state/threadListLayout.ts` and `state/threadGroups.ts` (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.ui

import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.session.ThreadWrite
import com.tajchert.trefoil.core.session.canSnoozeThread
import com.tajchert.trefoil.core.session.pinThreadWrites
import com.tajchert.trefoil.core.session.threadGroupMembers
import java.time.Instant

/** The labels of a group heading's Pin, Settle and Snooze items under one shelf; null is not offered. */
internal data class GroupHeadingMenu(val pin: String?, val settle: String?, val snooze: String?)

/** Pinning promotes snoozed and settled threads, so those headings do not offer it; archived threads take no action. */
internal fun groupHeadingMenu(section: String, members: List<ThreadSummary>): GroupHeadingMenu {
    if (section == "Archived") return GroupHeadingMenu(null, null, null)
    return GroupHeadingMenu(
        pin = if (section == "Snoozed" || section == "Settled") null else if (groupUnpins(section, members)) "Unpin group" else "Pin group",
        settle = if (section == "Settled") "Reopen group" else "Settle group",
        snooze = if (section == "Snoozed") "Wake group" else "Snooze group…",
    )
}

/** Under Pinned, or when everything under the heading ("Needs you" pulls pinned rows up) is already pinned. */
private fun groupUnpins(section: String, members: List<ThreadSummary>) = section == "Pinned" || members.all { it.pinnedAt != null }

/** Unpin also reaches pinned members the heading does not show: any of them would bring the group back to Pinned. */
internal fun groupPinWrites(environmentId: String, section: String, groupId: String, members: List<ThreadSummary>, threads: List<ThreadSummary>): List<ThreadWrite> =
    if (groupUnpins(section, members)) actionWrites(environmentId, threadGroupMembers(threads, groupId).filter { it.pinnedAt != null }, ThreadAction.Unpin)
    else pinThreadWrites(environmentId, members.filter { it.pinnedAt == null }, threads)

internal fun groupSettleWrites(environmentId: String, section: String, members: List<ThreadSummary>): List<ThreadWrite> =
    actionWrites(environmentId, members, if (section == "Settled") ThreadAction.Unsettle else ThreadAction.Settle)

/** Why the group cannot snooze (one blocked thread keeps it together); null when every member can. */
internal fun groupSnoozeBlocked(members: List<ThreadSummary>, now: Instant = Instant.now()): String? {
    val blocked = members.firstOrNull { !canSnoozeThread(it, now) } ?: return null
    return when {
        blocked.pendingChildRequestKind != null || (blocked.pendingRequestKind != null && blocked.pendingRequestKind != "user_input") ->
            "This thread is waiting on you. Respond to the pending request before snoozing it."
        blocked.pendingGuestMessageCount > 0 -> "A guest sent this thread a message. Review it before snoozing the thread."
        else -> "This thread is still starting a turn. Try again once it's running."
    }
}

/**
 * The members to snooze when the picker is confirmed: of those picked, the ones still in the group and not archived,
 * as list rows, which carry what a child thread is waiting on.
 */
internal fun groupSnoozeMembers(threads: List<ThreadSummary>, environmentId: String, groupId: String, ids: Set<String>): List<ThreadSummary> =
    threadListRows(threads, environmentId).filter { it.id in ids && it.group?.id == groupId && !it.archived && it.archivedAt == null }
