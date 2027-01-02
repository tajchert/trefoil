/* Presentation adapted from T3 Code mobile threadListV2 (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import com.tajchert.trefoil.ui.shell.RegisterShortcut
import com.tajchert.trefoil.ui.shell.ShortcutId
import com.tajchert.trefoil.ui.adaptive.LocalCompactHeight
import com.tajchert.trefoil.ui.adaptive.ThreadListChrome
import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.session.ComposerDraft
import com.tajchert.trefoil.core.session.ComposerDraftKey
import com.tajchert.trefoil.core.session.ThreadWrite
import com.tajchert.trefoil.core.session.hasContent
import com.tajchert.trefoil.core.session.joinThreadGroupWrites
import com.tajchert.trefoil.core.session.leaveThreadGroupWrites
import com.tajchert.trefoil.core.session.renameThreadGroupWrites
import com.tajchert.trefoil.core.session.threadGroupMembers
import java.time.Instant
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.isActive
import kotlin.coroutines.coroutineContext

internal data class ThreadShelf(val title: String, val threads: List<ThreadSummary>)
internal data class ThreadIndicator(val label: String, val kind: String)

/** Indicator kinds [threadConnectionIndicator] produces. */
internal val ThreadConnectionKinds = setOf("connecting", "reconnecting", "offline")

/**
 * T3 `resolveThreadConnectionStatus`: a thread the agent is still running (or idle on background work holding its
 * completion) shows the environment's connection instead, since its status can no longer be trusted. Null when the
 * connection is live or the thread is not active.
 */
internal fun threadConnectionIndicator(thread: ThreadSummary, connection: ConnectionStatus): ThreadIndicator? {
    val held = thread.parkedOnBackgroundWork
    val status = (thread.activityRunStatus ?: thread.status).lowercase(Locale.ROOT)
    if (!held && status !in setOf("preparing", "queued", "starting", "running", "waiting")) return null
    return when (connection) {
        ConnectionStatus.Connected -> null
        ConnectionStatus.Connecting -> ThreadIndicator("Connecting", "connecting")
        ConnectionStatus.Reconnecting -> ThreadIndicator("Reconnecting", "reconnecting")
        ConnectionStatus.Disconnected, ConnectionStatus.Error -> ThreadIndicator("Offline", "offline")
    }
}

/** [connection] defaults to live, which leaves the indicator on the thread's own status. */
internal fun threadIndicator(thread: ThreadSummary, connection: ConnectionStatus = ConnectionStatus.Connected): ThreadIndicator {
    val own = thread.pendingRequestKind?.lowercase(Locale.ROOT)
    val child = thread.pendingChildRequestKind?.lowercase(Locale.ROOT)
    val status = (if (thread.parkedOnBackgroundWork) "idle" else thread.activityRunStatus ?: thread.status).lowercase(Locale.ROOT)
    val offline = threadConnectionIndicator(thread, connection)
    return when {
        own == "user_input" -> ThreadIndicator("Needs input", "input")
        own != null && own != "auth_refresh" -> ThreadIndicator("Needs approval", "attention")
        thread.backgroundWorkNeedsUserAction -> ThreadIndicator("Needs input", "input")
        child == "user_input" -> ThreadIndicator("Needs input", "input")
        child != null && child != "auth_refresh" -> ThreadIndicator("Needs approval", "attention")
        own != null || child != null -> ThreadIndicator("Needs attention", "attention")
        status.contains("approval") -> ThreadIndicator("Needs approval", "attention")
        status in setOf("waiting_for_input", "awaiting_input") -> ThreadIndicator("Needs input", "input")
        offline != null -> offline
        thread.blockedOnThreadWait == true -> ThreadIndicator("Waiting", "waiting")
        status in setOf("preparing", "queued", "starting", "running", "waiting", "working", "streaming") -> ThreadIndicator(if (status == "queued") "Queued" else "Working", "working")
        status in setOf("failed", "error", "interrupted") -> ThreadIndicator(if (status == "interrupted") "Interrupted" else "Failed", "error")
        // T3 `resolveThreadListRowStatus`: where the row would be ready or parked, blocked tool calls nobody has seen ask for the user.
        thread.hasUnseenPermissionDenial() -> ThreadIndicator("Needs you", "input")
        status == "idle" -> ThreadIndicator("Waiting", "waiting")
        else -> ThreadIndicator("Ready", "ready")
    }
}
private fun timestamp(value: String?): Long = runCatching { Instant.parse(value).toEpochMilli() }.getOrDefault(0)
internal fun relativeThreadTime(value: String?, now: Long = System.currentTimeMillis()): String {
    val time = timestamp(value)
    if (time == 0L) return ""
    val minutes = ((now - time).coerceAtLeast(0) / 60_000)
    return when { minutes < 1 -> "now"; minutes < 60 -> "${minutes}m"; minutes < 1440 -> "${minutes / 60}h"; minutes < 10080 -> "${minutes / 1440}d"; else -> "${minutes / 10080}w" }
}
/**
 * T3 hides child conversations before searching, counting or partitioning its lists, and the copy a moved thread left in
 * [environmentId] once its continuation is listed too (T3 `movedThreadCopyKeys`).
 */
internal fun threadListRows(threads: List<ThreadSummary>, environmentId: String? = null): List<ThreadSummary> {
    val active = threads.filter { !it.archived && it.archivedAt == null && it.deletedAt == null }
    val byId = active.associateBy { it.id }
    val requests = mutableMapOf<String, String>()
    fun flag(id: String, kind: String) { if (requests[id] != "approval") requests[id] = kind }
    active.forEach { child ->
        val parentId = child.parentThreadId ?: return@forEach
        val ownRequest = child.pendingRequestKind?.takeIf { it != "auth_refresh" }?.let {
            if (it == "user_input") "user_input" else "approval"
        }
        if (child.sideChat) {
            val request = ownRequest ?: if (child.backgroundWorkNeedsUserAction) "user_input" else null
            if (request != null) flag(parentId, request)
            return@forEach
        }
        if (child.relationshipToParent != "subagent" || child.isProviderNativeSubagentThread()) return@forEach
        val live = if (child.activityRunStatusPresent) child.activityRunStatus != null
            else child.status in setOf("preparing", "starting", "running", "waiting")
        val liveRequest = if (live) ownRequest else null
        val request = liveRequest ?: if (child.backgroundWorkNeedsUserAction) "user_input" else null
        val rollsUp = when (request) {
            "approval" -> true
            "user_input" -> child.pendingRequestUserOnly || child.backgroundWorkNeedsUserAction
            else -> false
        }
        // T3: a captain's thread asks its captain, also without waiting and past its run; it is the user's once the captain cannot answer.
        val captain = byId[parentId]
        val leftByCaptain = child.asksCaptain(captain) &&
            (child.pendingRequestUserOnly || captain?.captainAnswerPending(child.pendingRequestCreatedAt) == false)
        val rolled = request?.takeIf { rollsUp } ?: if (leftByCaptain) "user_input" else return@forEach
        var parent: String? = parentId
        val seen = mutableSetOf(child.id)
        while (parent != null && seen.add(parent)) {
            flag(parent, rolled)
            val row = byId[parent]
            parent = if (row?.relationshipToParent == "subagent" || row?.sideChat == true) row.parentThreadId else null
        }
    }
    val movedCopies = movedThreadCopyIds(threads, environmentId)
    return threads.filter { it.deletedAt == null && it.relationshipToParent != "subagent" && !it.sideChat && it.id !in movedCopies }.map {
        val request = requests[it.id] ?: it.pendingChildRequestKind
        if (request == it.pendingChildRequestKind) it else it.copy(pendingChildRequestKind = request)
    }
}

private fun parsedTimestamp(value: String?): Long? = runCatching { Instant.parse(value).toEpochMilli() }.getOrNull()
private fun newestPendingUserInputAt(thread: ThreadSummary): Long? {
    var newest: Long? = null
    if (thread.pendingRequestKind == "user_input") {
        newest = parsedTimestamp(thread.pendingRequestCreatedAt) ?: return null
    }
    if (thread.backgroundWorkNeedsUserAction && thread.backgroundWorkUserActionAt != null) {
        val marked = parsedTimestamp(thread.backgroundWorkUserActionAt) ?: return null
        if (newest == null || marked > newest) newest = marked
    }
    return newest
}

private fun threadIsSnoozed(thread: ThreadSummary, now: Long): Boolean {
    if ((parsedTimestamp(thread.snoozedUntil) ?: return false) <= now) return false
    val request = thread.pendingRequestKind
    if (request != null && request != "user_input") return false
    if (request == "user_input" || thread.backgroundWorkNeedsUserAction) {
        val question = newestPendingUserInputAt(thread)
        val snoozed = parsedTimestamp(thread.snoozedAt)
        if (question == null || snoozed == null || question > snoozed) return false
    }
    if (thread.pendingChildRequestKind != null || thread.pendingGuestMessageCount > 0) return false
    val runtimeStatus = if (thread.parkedOnBackgroundWork) "idle" else thread.activityRunStatus ?: thread.status
    if (runtimeStatus in setOf("failed", "error")) {
        val failed = if (thread.latestRunId != null && thread.status == "failed") parsedTimestamp(thread.latestRunCompletedAt) else parsedTimestamp(thread.updatedAt)
        val snoozed = parsedTimestamp(thread.snoozedAt)
        if (snoozed == null || failed != null && failed > snoozed) return false
    }
    return true
}

/**
 * T3 `hasWorkingSideChat`: the threads whose side chat is at work (or waits on its subagents). Side chats have no row, so
 * read this from the full list, before [threadListRows] drops them.
 */
internal fun workingSideChatParents(threads: List<ThreadSummary>): Set<String> = threads.mapNotNullTo(HashSet()) {
    it.parentThreadId?.takeIf { _ -> it.sideChat && !it.archived && it.archivedAt == null && it.deletedAt == null && threadIsWorking(it) }
}

/** [heldBySideChat]: a side chat of it works ([workingSideChatParents]), which counts while the thread has no state of its own. */
internal fun threadIsWorking(thread: ThreadSummary, heldBySideChat: Boolean = false): Boolean {
    if (thread.pendingGuestMessageCount > 0) return false
    if (thread.pendingRequestKind != null && thread.pendingRequestKind != "auth_refresh" || thread.backgroundWorkNeedsUserAction || thread.pendingChildRequestKind != null) return false
    val status = if (thread.parkedOnBackgroundWork) "idle" else thread.activityRunStatus ?: thread.status
    val active = status in setOf("preparing", "queued", "starting", "running", "waiting", "working", "streaming")
    val idle = status == "idle" && !thread.hasUnseenPermissionDenial() && (thread.latestRunId != null || thread.activeProviderThreadId != null || thread.completionHeldBackgroundWork)
    val held = heldBySideChat && !threadHasFailure(thread) && !thread.hasUnseenPermissionDenial()
    if (!active && !idle && !held) return false
    val terminalRun = thread.latestRunId != null && thread.status !in setOf("preparing", "queued", "starting", "running", "waiting") && thread.activeRunId != thread.latestRunId
    return !(thread.interactionMode == "plan" && thread.hasActionableProposedPlan && terminalRun)
}

private fun threadHasFailure(thread: ThreadSummary): Boolean {
    val status = (if (thread.parkedOnBackgroundWork) "idle" else thread.activityRunStatus ?: thread.status)
        .lowercase(Locale.ROOT)
    return status in setOf("failed", "error")
}

private fun threadNeedsGroupAttention(thread: ThreadSummary): Boolean =
    threadNeedsYou(thread) ||
        thread.pendingGuestMessageCount > 0 ||
        threadHasFailure(thread) ||
        (thread.interactionMode == "plan" && thread.hasActionableProposedPlan)

/**
 * Keeps each inbox group in one shelf (T3 `placeInboxGroups`): a pinned member keeps the group in
 * Pinned; otherwise a working member puts it in Working until any member needs attention. Snoozed,
 * settled and archived decisions stay per thread.
 */
private fun placeInboxGroups(groups: MutableMap<String, MutableList<ThreadSummary>>) {
    val pinned = groups["Pinned"] ?: mutableListOf()
    val active = groups["Threads"] ?: mutableListOf()
    val working = groups["Working"] ?: mutableListOf()
    val pinnedGroups = pinned.mapNotNullTo(HashSet()) { it.group?.id }
    val workingGroups = working.mapNotNullTo(HashSet()) { it.group?.id?.takeIf { id -> id !in pinnedGroups } }
    if (pinnedGroups.isEmpty() && workingGroups.isEmpty()) return
    for (thread in active + working) {
        val groupId = thread.group?.id ?: continue
        // A captain is always at work and never waits in Working, so neither does its group.
        if (threadNeedsGroupAttention(thread) || thread.captain != null) workingGroups.remove(groupId)
    }
    val buckets = listOf(pinned, active, working)
    val snapshot = buckets.map { it.toList().also { _ -> it.clear() } }
    snapshot.forEachIndexed { index, rows ->
        for (thread in rows) {
            val id = thread.group?.id
            val target = when {
                id == null -> buckets[index]
                id in pinnedGroups -> pinned
                id in workingGroups -> working
                else -> active
            }
            target.add(thread)
        }
    }
    if (pinned.isNotEmpty()) groups["Pinned"] = pinned else groups.remove("Pinned")
    if (active.isNotEmpty()) groups["Threads"] = active else groups.remove("Threads")
    if (working.isNotEmpty()) groups["Working"] = working else groups.remove("Working")
}

/** [sideChatParents] must come from the full list when [threads] already went through [threadListRows]. */
internal fun threadShelves(
    threads: List<ThreadSummary>, now: Long = System.currentTimeMillis(), sideChatParents: Set<String> = workingSideChatParents(threads),
): List<ThreadShelf> {
    val groups = threadListRows(threads).groupBy {
        when {
            it.archived || it.archivedAt != null -> "Archived"
            threadIsSnoozed(it, now) -> "Snoozed"
            it.settledOverride == "settled" -> "Settled"
            it.pinnedAt != null -> "Pinned"
            it.captain == null && threadIsWorking(it, it.id in sideChatParents) -> "Working"
            else -> "Threads"
        }
    }.mapValuesTo(LinkedHashMap()) { it.value.toMutableList() }
    placeInboxGroups(groups)
    return listOf("Pinned", "Threads", "Working", "Snoozed", "Settled", "Archived").mapNotNull { title ->
        val rows = groups[title] ?: return@mapNotNull null
        val sorted = if (title == "Pinned") rows.sortedWith(compareBy<ThreadSummary> { it.pinOrderKey == null }.thenBy { it.pinOrderKey.orEmpty() }.thenByDescending { timestamp(it.createdAt) }.thenBy { it.id })
        else rows.sortedWith(compareByDescending<ThreadSummary> {
            when (title) {
                "Working" -> maxOf(timestamp(if (it.latestUserAuthoredMessageAtPresent || it.latestUserAuthoredMessageAt != null) it.latestUserAuthoredMessageAt else it.latestRunRequestedAt), timestamp(it.createdAt))
                "Settled" -> parsedTimestamp(it.settledAt) ?: listOfNotNull(parsedTimestamp(it.latestUserMessageAt), parsedTimestamp(it.latestRunRequestedAt), parsedTimestamp(it.latestRunStartedAt), parsedTimestamp(it.latestRunCompletedAt)).maxOrNull() ?: timestamp(it.updatedAt)
                "Snoozed" -> -timestamp(it.snoozedUntil)
                // Every report from its threads wakes a captain, so its runs are not returns and never move it.
                "Threads" -> if (it.captain != null) maxOf(timestamp(it.createdAt), timestamp(it.unsettledAt))
                    else maxOf(timestamp(it.createdAt), timestamp(it.unsettledAt), timestamp(it.latestRunRequestedAt), timestamp(it.latestRunCompletedAt))
                else -> timestamp(it.updatedAt)
            }
        }.thenBy { it.id })
        val grouped = adjacentGroupMembers(sorted)
        ThreadShelf(title, if (title == "Threads") captainsFirst(grouped) else grouped)
    }
}

/** T3 `captainsFirst`: captains lead the inbox. A captain in a group brings the group along. */
private fun captainsFirst(threads: List<ThreadSummary>): List<ThreadSummary> {
    val captainGroups = threads.filter { it.captain != null }.mapNotNullTo(HashSet()) { it.group?.id }
    val (leading, rest) = threads.partition { it.captain != null || it.group?.id in captainGroups }
    return leading + rest
}


/** Chip filters on the thread list. */
internal enum class ThreadFilter { All, NeedsYou, Working }

/** A presentation group of the list. [folded] groups render as a single expandable row (Settled, Archived). */
internal data class ThreadSection(val title: String, val threads: List<ThreadSummary>, val folded: Boolean = false)

internal fun threadNeedsYou(thread: ThreadSummary): Boolean = threadIndicator(thread).kind in setOf("attention", "input")

/**
 * Maps T3's shelves onto the design's grouping without changing membership rules: open threads that need a
 * reply are pulled up into "Needs you"; the inbox shelf ("Threads") is presented as "Recent"; Settled and
 * Archived fold into expandable rows. Settled and snoozed threads are never pulled up.
 */
internal fun threadSections(shelves: List<ThreadShelf>, filter: ThreadFilter = ThreadFilter.All, sideChatParents: Set<String> = emptySet()): List<ThreadSection> {
    val shelf = shelves.associate { it.title to it.threads }
    val pinned = shelf["Pinned"].orEmpty()
    val working = shelf["Working"].orEmpty()
    val inbox = shelf["Threads"].orEmpty()
    val needs = adjacentGroupMembers((pinned + inbox + working).filter(::threadNeedsYou))
    val needIds = needs.mapTo(HashSet()) { it.id }
    val needsGroupIds = needs.mapNotNullTo(HashSet()) { it.group?.id }
    val allNeeds = if (needsGroupIds.isEmpty()) needs else adjacentGroupMembers((pinned + inbox + working).filter { it.id in needIds || it.group?.id in needsGroupIds })
    val allNeedIds = allNeeds.mapTo(HashSet()) { it.id }
    fun open(rows: List<ThreadSummary>, excludedIds: Set<String>) = adjacentGroupMembers(rows.filter { it.id !in excludedIds })
    val sections = when (filter) {
        ThreadFilter.NeedsYou -> listOf(ThreadSection("Needs you", needs))
        ThreadFilter.Working -> listOf(ThreadSection("Working", adjacentGroupMembers((open(pinned, needIds) + open(working, needIds)).filter { it.captain == null && threadIsWorking(it, it.id in sideChatParents) })))
        ThreadFilter.All -> listOf(
            ThreadSection("Needs you", allNeeds), ThreadSection("Pinned", open(pinned, allNeedIds)), ThreadSection("Working", open(working, allNeedIds)),
            ThreadSection("Recent", open(inbox, allNeedIds)), ThreadSection("Snoozed", shelf["Snoozed"].orEmpty()),
            ThreadSection("Settled", shelf["Settled"].orEmpty(), folded = true), ThreadSection("Archived", shelf["Archived"].orEmpty(), folded = true))
    }
    return sections.filter { it.threads.isNotEmpty() }
}

/**
 * Fits [sections] to a slim shell ([older] non-null): the Settled shelf lists only rows at or above [projectId]'s scope
 * frontier ([OlderSettledThreads.listsSettled]), and stays present while "Load older threads" applies, so the row has a
 * place. A search lists every held match (it reads only rows this client holds; unpaged threads need "Load older
 * threads", which stays offered). Without [older] (servers without `shellOlderSettled`) [sections] are unchanged.
 */
internal fun olderSettledSections(sections: List<ThreadSection>, older: OlderSettledThreads?, projectId: String?, threads: List<ThreadSummary>, filter: ThreadFilter, query: String): List<ThreadSection> {
    if (older == null || filter != ThreadFilter.All) return sections
    val fitted = sections.map { section ->
        if (section.title == "Settled" && query.isBlank()) section.copy(threads = section.threads.filter { older.listsSettled(it, projectId) }) else section
    }
    val more = older.canLoadMore(projectId, threads)
    val withSettled = if (more && fitted.none { it.title == "Settled" }) {
        val at = fitted.indexOfFirst { it.title == "Archived" }.takeIf { it >= 0 } ?: fitted.size
        fitted.toMutableList().apply { add(at, ThreadSection("Settled", emptyList(), folded = true)) }
    } else fitted
    return withSettled.filter { it.threads.isNotEmpty() || (it.title == "Settled" && more) }
}

internal fun threadFilterCounts(shelves: List<ThreadShelf>, sideChatParents: Set<String> = emptySet()): Map<ThreadFilter, Int> = mapOf(
    ThreadFilter.All to shelves.filter { it.title != "Archived" }.sumOf { it.threads.size },
    ThreadFilter.NeedsYou to threadSections(shelves, ThreadFilter.NeedsYou).sumOf { it.threads.size },
    ThreadFilter.Working to threadSections(shelves, ThreadFilter.Working, sideChatParents).sumOf { it.threads.size },
)

/** Everything the thread list's rows, shelves and chip counts derive from (besides drafts). */
internal data class ThreadListInputs(
    val threads: List<ThreadSummary>, val environmentId: String?, val projects: Map<String, Project>, val projectId: String?,
    val query: String, val filter: ThreadFilter, val now: Long, val older: OlderSettledThreads?,
    /** Threads the server matched by message, and rows of older settled matches this client does not hold. */
    val messageMatches: Set<String> = emptySet(), val searchRows: List<ThreadSummary> = emptyList(),
)

/** [ThreadListInputs] without the clock and the filter: the key of the clock-free half ([searchedThreadRows]). */
internal val ThreadListInputs.rowKey: ThreadListInputs get() = copy(now = 0L, filter = ThreadFilter.All)

/** The clock-free half of the model: rows for the machine and project, searched, plus the slim shell's older counts. */
internal data class SearchedThreadRows(
    val filtered: List<ThreadSummary>, val olderUnloaded: Int, val olderHidden: Int, val liveTiming: Boolean,
    /** [workingSideChatParents] of the unfiltered threads: [filtered] no longer holds the side chats. */
    val sideChatParents: Set<String> = emptySet(),
)

/** The derived thread list: what [ThreadList] shows, and the [inputs] it was derived for (older than the current ones while a large shell recomputes). */
internal data class ThreadListModel(
    val inputs: ThreadListInputs,
    val sections: List<ThreadSection>, val olderUnloaded: Int, val olderHidden: Int, val counts: Map<ThreadFilter, Int>, val liveTiming: Boolean,
)

/**
 * Search result rows the shell does not hold. They are older settled threads, so they are listed under Settled; archived
 * ones stay out.
 */
private fun unheldSearchRows(threads: List<ThreadSummary>, searchRows: List<ThreadSummary>): List<ThreadSummary> {
    if (searchRows.isEmpty()) return emptyList()
    val held = threads.mapTo(HashSet()) { it.id }
    return searchRows.filter { it.id !in held && !it.archived && it.archivedAt == null }.distinctBy { it.id }
        .map { if (it.settledOverride == "settled") it else it.copy(settledOverride = "settled") }
}

/** Whether the row itself says why [query] found it. */
internal fun threadTitleMatches(thread: ThreadSummary, query: String): Boolean =
    thread.title.straightApostrophes().contains(query.trim().straightApostrophes(), ignoreCase = true)

/** Rows for the machine, the project filter and the search (every field against the trimmed query, or a message match); independent of the clock. */
internal fun searchedThreadRows(inputs: ThreadListInputs): SearchedThreadRows = with(inputs) {
    val unheld = if (query.isBlank()) emptyList() else unheldSearchRows(threads, searchRows)
    val listed = threadListRows(if (unheld.isEmpty()) threads else threads + unheld, environmentId)
    // The server matched these by its own rules (words, not a substring), so they are not filtered again.
    val unheldIds = unheld.mapTo(HashSet()) { it.id }
    val inProject = if (projectId == null) listed else listed.filter { it.projectId == projectId }
    val needle = query.trim().straightApostrophes()
    val filtered = if (query.isBlank()) inProject else inProject.filter { thread ->
        thread.id in unheldIds || thread.id in messageMatches && !thread.archived && thread.archivedAt == null || listOf(thread.title, thread.latestMessage, projects[thread.projectId]?.title.orEmpty(), thread.branch.orEmpty()).any { it.straightApostrophes().contains(needle, ignoreCase = true) }
    }
    // Result rows not held are in the Settled shelf already, so they leave the "still on the server" count.
    val listedUnheld = if (unheldIds.isEmpty()) 0 else filtered.count { it.id in unheldIds }
    val olderUnloaded = ((older?.unloaded(projectId, threads) ?: 0) - listedUnheld).coerceAtLeast(0)
    // Held rows below the frontier are not listed yet but belong to the shelf's count (a search lists them).
    val olderHidden = if (query.isBlank()) older?.hidden(projectId, threads) ?: 0 else 0
    val liveTiming = filtered.any { thread ->
        (threadIndicator(thread).kind == "working" && threadWorkStartedAt(thread) != null) ||
            (threadIndicator(thread).kind == "waiting" && validThreadInstant(thread.latestRunCompletedAt) != null)
    }
    SearchedThreadRows(filtered, olderUnloaded, olderHidden, liveTiming, workingSideChatParents(threads))
}

/**
 * The thread list in one pure pass: [searchedThreadRows] (pass [rows] when they are already known for [inputs]'s [rowKey]),
 * shelves at [ThreadListInputs.now], sections for the filter with the slim shell's Settled fitting, and the chip counts.
 */
internal fun threadListModel(inputs: ThreadListInputs, rows: SearchedThreadRows = searchedThreadRows(inputs)): ThreadListModel = with(inputs) {
    val shelves = threadShelves(rows.filtered, now, rows.sideChatParents)
    val sections = olderSettledSections(threadSections(shelves, filter, rows.sideChatParents), older, projectId, threads, filter, query)
    // "All" also counts older settled threads still on the server (slim shells); the shelves hold only loaded rows.
    val counts = threadFilterCounts(shelves, rows.sideChatParents).let { if (rows.olderUnloaded > 0 && query.isBlank()) it + (ThreadFilter.All to it.getValue(ThreadFilter.All) + rows.olderUnloaded) else it }
    ThreadListModel(inputs, sections, rows.olderUnloaded, rows.olderHidden, counts, rows.liveTiming)
}

/** Shells at least this large derive the list off the main thread; smaller ones (and every first frame) derive it in place. */
internal const val THREAD_LIST_OFF_MAIN_THRESHOLD = 200

/**
 * Derives a model for each of [inputs] on [context] and hands it to [emit], one run at a time: a run always completes, and the
 * next takes the newest inputs (conflated), so churn faster than a run still lands a result after every run. Inputs equal to
 * the last model's are skipped, and the searched rows are reused while only the clock or the filter changed.
 */
internal suspend fun produceThreadListModels(
    inputs: Flow<ThreadListInputs>, initial: ThreadListModel, initialRows: SearchedThreadRows,
    context: CoroutineContext = Dispatchers.Default, search: (ThreadListInputs) -> SearchedThreadRows = ::searchedThreadRows,
    emit: (ThreadListModel) -> Unit,
) {
    var last = initial
    var cached = initial.inputs.rowKey to initialRows
    inputs.conflate().collect { next ->
        if (next == last.inputs) return@collect
        val reuse = cached.takeIf { it.first == next.rowKey }?.second
        val (rows, model) = withContext(context) {
            val rows = reuse ?: search(next)
            rows to threadListModel(next, rows)
        }
        cached = next.rowKey to rows
        last = model
        emit(model)
    }
}

/**
 * [threadListModel] for [inputs], memoized, with the search keyed apart from the clock so a tick only re-shelves. Below
 * [THREAD_LIST_OFF_MAIN_THRESHOLD] threads it is computed in composition (cheap, and deterministic for tests and screenshots).
 * A larger shell computes its first model in place and every later one on [Dispatchers.Default] through one long-lived
 * [produceThreadListModels], showing the previous model (whose [ThreadListModel.inputs] then differ) until the next lands.
 */
@Composable
internal fun rememberThreadListModel(inputs: ThreadListInputs): ThreadListModel {
    if (inputs.threads.size < THREAD_LIST_OFF_MAIN_THRESHOLD) {
        val rows = remember(inputs.rowKey) { searchedThreadRows(inputs) }
        return remember(rows, inputs) { threadListModel(inputs, rows) }
    }
    val latest by rememberUpdatedState(inputs)
    val initialRows = remember { searchedThreadRows(inputs) }
    val initial = remember { threadListModel(inputs, initialRows) }
    val model by produceState(initial) {
        produceThreadListModels(snapshotFlow { latest }, initial, initialRows) { value = it }
    }
    return model
}

/** Whether [model] still shows the list for [current] (the clock aside): a large shell's model lags its inputs briefly. */
internal fun threadListModelCurrent(model: ThreadListModel, current: ThreadListInputs): Boolean =
    model.inputs.copy(now = 0L) == current.copy(now = 0L)

private val defaultExpanded = listOf("Drafts", "Needs you", "Pinned", "Working", "Recent")
private val selectionSaver = Saver<Set<String>, ArrayList<String>>(save = { ArrayList(it) }, restore = { it.toSet() })

/**
 * Unsent new-thread prompts to list for [environmentId], newest first: only drafts with text whose project is in [projects]
 * (a draft of a missing project stays stored but hidden), narrowed by the project filter and the search query.
 */
internal fun threadDraftRows(drafts: Map<ComposerDraftKey, ComposerDraft>, environmentId: String?, projects: Map<String, Project>, projectId: String?, query: String = ""): List<Pair<ComposerDraft, Project>> =
    drafts.values.mapNotNull { draft ->
        val key = draft.key as? ComposerDraftKey.NewThread ?: return@mapNotNull null
        if (key.environmentId != environmentId || !draft.hasContent() || (projectId != null && key.projectId != projectId)) return@mapNotNull null
        val project = projects[key.projectId] ?: return@mapNotNull null
        if (query.isNotBlank() && listOf(draft.text, project.title).none { it.straightApostrophes().contains(query.trim().straightApostrophes(), ignoreCase = true) }) return@mapNotNull null
        draft to project
    }.sortedByDescending { it.first.updatedAtMillis }

/**
 * The machine has no shell snapshot yet ([ClientState.shellLoaded]) while a connection is being made or is live: the
 * list shows placeholder rows, never "no threads", until the first snapshot arrives.
 */
internal fun threadListLoading(state: ClientState): Boolean = !state.hasShellRows() &&
    state.connection in setOf(ConnectionStatus.Connecting, ConnectionStatus.Reconnecting, ConnectionStatus.Connected)

/**
 * Rows on screen are not live yet: kept from an earlier connection or restored from the on-device cache while the
 * connection is made, or resuming before its `synchronized` marker. The list shows them under the progress bar.
 */
internal fun threadListUpdating(state: ClientState): Boolean = state.shellLoaded && !state.shellLive && state.threads.isNotEmpty() &&
    state.connection in setOf(ConnectionStatus.Connecting, ConnectionStatus.Reconnecting, ConnectionStatus.Connected)

/** "No threads" is a fact only about a loaded shell; while it is loading or never loaded the list stays blank. */
internal fun threadListShowsEmpty(state: ClientState): Boolean = state.hasShellRows() && !state.busy

/** Rows on screen came from a snapshot, also when a client does not report [ClientState.shellLoaded]. */
private fun ClientState.hasShellRows() = shellLoaded || threads.isNotEmpty()

/**
 * Threads list: header (machine pill or machine title on the rail layout), inline search, filter chips,
 * grouped rows and the New action. [selectedId] highlights a row only where the detail pane is visible.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ThreadList(
    state: ClientState, select: (String) -> Unit, create: () -> Unit,
    onAction: (ThreadTarget, ThreadAction, String?) -> Unit = { _, _, _ -> },
    selectedId: String? = null,
    shell: ShellActions? = null,
    banner: @Composable () -> Unit = {},
    isRefreshing: Boolean = false,
    onRefresh: () -> Unit = {},
    composerDrafts: ComposerDraftUi = ComposerDraftUi(),
    onOpenDraft: (String) -> Unit = {},
    onDiscardDraft: (ComposerDraft) -> Unit = {},
    chrome: ThreadListChrome = ThreadListChrome(),
    onLoadOlder: (String?) -> Unit = {},
    swipes: SwipeActions = SwipeActions(),
    /** Bulk and group changes from the selection bar and the group headings, one command per thread. */
    onWrite: (List<ThreadWrite>) -> Unit = {},
    /** Threads selected when first composed, so a screenshot can show the selection bar. */
    initialSelection: List<String> = emptyList(),
    /** The search field's text and the server's answer when first composed, for screenshots. */
    initialQuery: String = "",
    initialSearchAnswer: MessageSearchAnswer? = null,
    searchRules: MessageSearchRules = CoreMessageSearchRules,
) {
    LocalRecompositionProbe.current?.invoke("ThreadList")
    var query by rememberSaveable(state.environment?.id) { mutableStateOf(initialQuery) }
    var searching by rememberSaveable(state.environment?.id) { mutableStateOf(false) }
    val recents = rememberRecentSearches(state.environment?.id)
    LaunchedEffect(searching, recents) { if (searching) recents.load() }
    // Ctrl+K / Ctrl+F: the Search button's state change, then the query field takes focus (an open field is just focused, not closed).
    val searchFocus = remember { FocusRequester() }
    RegisterShortcut(ShortcutId.SearchThreads) {
        if (searching || query.isNotEmpty()) runCatching { searchFocus.requestFocus() } else searching = true
    }
    var projectId by rememberSaveable(state.environment?.id) { mutableStateOf<String?>(null) }
    var filter by rememberSaveable(state.environment?.id) { mutableStateOf(ThreadFilter.All) }
    val projects = remember(state.projects) { state.projects.associateBy { it.id } }
    LaunchedEffect(projects, projectId) { if (projectId != null && projectId !in projects) projectId = null }
    var expanded by rememberSaveable(state.environment?.id) { mutableStateOf(defaultExpanded) }
    val fixedClock = LocalFixedClock.current
    var now by remember { mutableLongStateOf(fixedClock ?: System.currentTimeMillis()) }
    val older = state.olderSettled
    // Message search: only on a live connection; its matches join the title matches below.
    val searchUi = LocalThreadSearch.current
    val environmentId = state.environment?.id
    val connected = state.connection == ConnectionStatus.Connected
    val messages = remember(environmentId, connected) { MessageSearchController(initialSearchAnswer) }
    val searchMessages by rememberUpdatedState(searchUi.searchMessages)
    val searchable = remember(query, searchRules) { query.isNotBlank() && searchRules.searchable(query.trim()) }
    val messageEligible = searchable && connected && environmentId != null && searchUi.searchMessages != null && !messages.unsupported
    LaunchedEffect(messages, messages.round, messageEligible, projectId, query.trim()) {
        if (messageEligible) messages.search(projectId, query) { text, project ->
            searchMessages?.invoke(environmentId.orEmpty(), text, project) ?: MessageSearchResult(emptyList())
        }
    }
    val found = remember(messageEligible, projectId, query, messages.answer) { shownMessageSearch(messageEligible, projectId, query, messages.answer) }
    val searchRows = remember(messages, found.threads, state.threads) { messages.stillListed(found.threads, state.threads) }
    // A row this client does not hold gets no shell update, so a write to one asks the search again.
    fun wroteTo(ids: List<String>) {
        if (found.threads.any { it.id in ids }) messages.askAgain(MESSAGE_SEARCH_AFTER_WRITE_MS)
    }
    val act: (ThreadTarget, ThreadAction, String?) -> Unit = { target, action, value -> onAction(target, action, value); wroteTo(listOf(target.threadId)) }
    // Rows, shelves, sections and counts in one pure pass; a large shell computes it off the main thread (see rememberThreadListModel).
    val listInputs = ThreadListInputs(state.threads, state.environment?.id, projects, projectId, query, filter, now, older, found.matches.keys, searchRows)
    val model = rememberThreadListModel(listInputs)
    // While a large shell recomputes, its sections are for older inputs: no "nothing here" flash when they run empty.
    val modelCurrent = threadListModelCurrent(model, listInputs)
    val sections = model.sections
    val olderUnloaded = model.olderUnloaded
    val olderHidden = model.olderHidden
    val counts = model.counts
    val liveTiming = model.liveTiming
    // Drafts belong to "All": the Needs you and Working chips are about threads.
    // Keyed on the new-thread drafts only (equal maps): typing a reply does not rebuild the shelf.
    val newThreadDrafts = remember(composerDrafts.drafts) { composerDrafts.drafts.filterKeys { it is ComposerDraftKey.NewThread } }
    val draftRows = remember(newThreadDrafts, state.environment?.id, projects, projectId, query, filter) {
        if (filter == ThreadFilter.All) threadDraftRows(newThreadDrafts, state.environment?.id, projects, projectId, query) else emptyList()
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, liveTiming, state.threads) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (coroutineContext.isActive) {
                val current = fixedClock ?: System.currentTimeMillis()
                now = current
                delay(nextThreadClockDelay(current, liveTiming, state.threads.mapNotNull { validThreadInstant(it.snoozedUntil) }))
            }
        }
    }
    // Creating a thread depends on the shell, not on the open thread's refresh state.
    val canCreate = state.canStartNewThread
    val c = Tf.colors
    // A rail beside the list already has the New action, so the list shows neither a FAB nor a button.
    val railBeside = chrome.railPresent
    fun sectionOpen(section: ThreadSection) = query.isNotBlank() || filter != ThreadFilter.All || section.title in expanded
    // Multi-select: the thread ids picked on this machine. Only rows on screen stay selected, so nothing hidden is acted on.
    var selection by rememberSaveable(state.environment?.id, stateSaver = selectionSaver) { mutableStateOf(initialSelection.toSet()) }
    val selecting = selection.isNotEmpty()
    val visible = remember(selecting, sections, query.isNotBlank(), filter, expanded) {
        if (selecting) sections.filter(::sectionOpen).flatMap { it.threads } else emptyList()
    }
    val chosen = remember(visible, selection) { visible.filter { it.id in selection } }
    LaunchedEffect(selecting, visible, modelCurrent) {
        if (selecting && modelCurrent) selection = selection intersect visible.mapTo(HashSet()) { it.id }
    }
    BackHandler(selecting) { selection = emptySet() }
    val writable = threadsWritable(state)
    val groupsWritable = writable && state.threadGroupsEnabled
    // A dialog belongs to the machine it was opened on and closes when the machine changes.
    val threadDialogs = rememberThreadDialogs(state.environment?.id)
    var bulkSnoozing by rememberSaveable(state.environment?.id) { mutableStateOf(false) }
    var addingToGroup by rememberSaveable(state.environment?.id) { mutableStateOf(false) }
    var renamingGroup by rememberSaveable(state.environment?.id) { mutableStateOf<String?>(null) }
    var ungrouping by rememberSaveable(state.environment?.id) { mutableStateOf<String?>(null) }
    // The threads under the heading being snoozed, and why a group could not snooze.
    var snoozingGroup by rememberSaveable(state.environment?.id) { mutableStateOf(emptyList<String>()) }
    var snoozingGroupId by rememberSaveable { mutableStateOf("") }
    var snoozeBlocked by rememberSaveable(state.environment?.id) { mutableStateOf<String?>(null) }
    val liveState by rememberUpdatedState(state)
    fun write(writes: List<ThreadWrite>) {
        selection = emptySet()
        if (writes.isNotEmpty()) onWrite(writes)
        wroteTo(writes.map { it.target.threadId })
    }
    val bulk = bulkSelection(chosen)
    CompositionLocalProvider(LocalThreadDialogs provides threadDialogs) { Column(Modifier.fillMaxSize().background(c.bg)) {
        if (selecting) {
            ThreadSelectionHeader(chosen.size, allSelected = chosen.size == visible.size, compactHeight = LocalCompactHeight.current,
                onClose = { selection = emptySet() }, onToggleAll = { selection = if (chosen.size == visible.size) emptySet() else visible.mapTo(HashSet()) { it.id } }) {
                SelectionMore(state, chosen, groupsWritable, onAction = { target, action, value -> selection = emptySet(); act(target, action, value) },
                    onAddToGroup = { addingToGroup = true },
                    onRemoveFromGroup = { write(leaveThreadGroupWrites(state.environment?.id.orEmpty(), chosen)) })
            }
        } else ThreadListHeader(state, shell, onSearch = { if (searching || query.isNotEmpty()) { recents.remember(query); searching = false; query = "" } else searching = true },
            chrome = chrome, compactHeight = LocalCompactHeight.current)
        banner()
        if (searching || query.isNotEmpty()) Box(Modifier.focusRequester(searchFocus).focusGroup()) { ThreadSearchField(query, { query = it }, onSubmit = { recents.remember(query) }) { recents.remember(query); query = ""; searching = false } }
        if (selecting) ThreadSelectionActions(bulk, writable, writable && state.threadActionsConfigured,
            onSettle = {
                val environment = state.environment?.id.orEmpty()
                write(if (bulk.unsettles) actionWrites(environment, bulk.unsettle, ThreadAction.Unsettle) else actionWrites(environment, bulk.settle, ThreadAction.Settle))
            },
            onSnooze = { if (bulk.wakes) write(actionWrites(state.environment?.id.orEmpty(), bulk.wake, ThreadAction.Wake)) else bulkSnoozing = true })
        else ThreadFilterChips(filter, counts, state.projects, projects[projectId], { filter = it }, { projectId = it },
            tabletChrome = chrome != ThreadListChrome())
        val loading = threadListLoading(state)
        val nothingListed = draftRows.isEmpty() && sections.all { it.threads.isEmpty() }
        if ((state.busy || loading) && state.threads.isEmpty() || threadListUpdating(state) || found.searching && nothingListed) LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp).height(2.dp), color = c.accent, trackColor = c.s2)
        PullToRefreshBox(isRefreshing, { messages.askAgain(); onRefresh() }, Modifier.weight(1f).fillMaxWidth()) {
            val bottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = bottomInset + if (railBeside) 24.dp else 96.dp)) {
                if (searching && query.isBlank() && recents.queries.isNotEmpty()) {
                    item(key = "recent-searches") { RecentSearchList(recents.queries, pick = { query = it }, clear = recents::clear) }
                }
                if (sections.isEmpty() && draftRows.isEmpty()) {
                    if (loading) item(key = "loading") { ThreadListLoading() }
                    // "No matching threads" waits for the message search to answer.
                    else if (modelCurrent && !found.searching && threadListShowsEmpty(state)) item(key = "empty") {
                        ThreadListEmpty(searching = query.isNotBlank() || filter != ThreadFilter.All || projectId != null, error = found.error)
                    }
                }
                if (draftRows.isNotEmpty()) {
                    val draftsOpen = query.isNotBlank() || "Drafts" in expanded
                    item(key = "shelf:Drafts", contentType = "shelf") {
                        ShelfLabel("Drafts", draftRows.size, draftsOpen, dot = null) { expanded = if ("Drafts" in expanded) expanded - "Drafts" else expanded + "Drafts" }
                    }
                    if (draftsOpen) items(draftRows, key = { (draft, _) -> "draft:${(draft.key as ComposerDraftKey.NewThread).projectId}" }, contentType = { "draft" }) { (draft, project) ->
                        DraftRow(draft, project, now, { onOpenDraft(project.id) }, tabletChrome = chrome != ThreadListChrome()) { onDiscardDraft(draft) }
                    }
                }
                sections.forEach { section ->
                    val open = sectionOpen(section)
                    val toggle = { expanded = if (section.title in expanded) expanded - section.title else expanded + section.title }
                    item(key = "shelf:${section.title}", contentType = "shelf") {
                        if (section.folded) FoldedShelfRow(section.title, section.threads.size + if (section.title == "Settled") olderUnloaded + olderHidden else 0, open, toggle)
                        else ShelfLabel(section.title, section.threads.size, open, dot = if (section.title == "Needs you") c.amber else null, toggle = toggle)
                    }
                    if (open) {
                        val outlines = threadGroupRows(section.threads)
                        items(section.threads, key = { "thread:${section.title}:${it.id}" }, contentType = { "thread" }) { thread ->
                            val outline = outlines[thread]
                            val heading = outline?.heading
                            // Only a row its title does not explain shows the message, and opens at it.
                            val match = found.matches[thread.id]?.takeIf { !thread.archived && thread.archivedAt == null && !threadTitleMatches(thread, query) }
                            val excerpt = match?.let { remember(it, found.query, searchRules) { MessageExcerpt(it.source, it.snippet, searchRules.ranges(it.snippet, found.query)) } }
                            ThreadRow(state, thread, projects[thread.projectId], threadRowClock(thread, state.connection, state.environment?.id, now, fixedClock != null), selected = thread.id == selectedId, onAction = act,
                                replyDraft = composerDrafts.drafts[ComposerDraftKey.Reply(state.environment?.id.orEmpty(), thread.id)]?.takeIf { it.hasContent() },
                                tabletChrome = chrome != ThreadListChrome(), outline = outline,
                                checked = if (selecting) thread.id in selection else null,
                                onCheck = if (state.environment == null) null else ({ selection = if (thread.id in selection) selection - thread.id else selection + thread.id }),
                                swipes = swipes,
                                excerpt = excerpt,
                                groupMenu = if (heading == null || selecting || !state.threadGroupsEnabled) null else ({
                                    val environment = state.environment?.id.orEmpty()
                                    val members = section.threads.filter { it.group?.id == outline.groupId }
                                    ThreadGroupMenu(thread.group?.name.orEmpty(), groupsWritable, onRename = { renamingGroup = outline.groupId }, onUngroup = { ungrouping = outline.groupId },
                                        actions = groupHeadingMenu(section.title, members), configured = groupsWritable && state.threadActionsConfigured,
                                        onPin = { write(groupPinWrites(environment, section.title, outline.groupId, members, state.threads)) },
                                        onSettle = { write(groupSettleWrites(environment, section.title, members)) },
                                        onSnooze = { if (section.title == "Snoozed") write(actionWrites(environment, members, ThreadAction.Wake)) else { snoozingGroupId = outline.groupId; snoozingGroup = members.map { it.id } } })
                                })) {
                                recents.remember(query)
                                // `select` still runs for the caller's own navigation.
                                if (match != null) searchUi.openAt(thread.id, searchRules.find(match, found.query))
                                select(thread.id)
                            }
                        }
                        if (section.title == "Settled" && older != null && older.canLoadMore(projectId, state.threads)) {
                            item(key = "older:${projectId.orEmpty()}", contentType = "older") {
                                LoadOlderThreadsRow(olderUnloaded, older.pages[projectId]?.status ?: OlderSettledStatus.Ready,
                                    enabled = state.connection == ConnectionStatus.Connected) { onLoadOlder(projectId) }
                            }
                        }
                    }
                }
            }
            // The FAB sits at the end; the pill leaves room for it and for the system bars.
            HostPressureHost(state, now, select, Modifier.align(Alignment.BottomStart).navigationBarsPadding()
                .padding(start = 16.dp, end = if (railBeside) 16.dp else 88.dp, bottom = 16.dp).avoidSnackbar())
            if (!railBeside && !selecting) NewThreadFab(canCreate, create, Modifier.align(Alignment.BottomEnd).navigationBarsPadding().padding(end = 16.dp, bottom = 16.dp).avoidSnackbar())
        }
    } }
    val environment = state.environment?.id ?: return
    ThreadDialogsHost(threadDialogs, state, { id -> state.threads.firstOrNull { it.id == id } ?: searchRows.firstOrNull { it.id == id } }) { target, action, value -> selection = emptySet(); act(target, action, value) }
    if (bulkSnoozing) {
        val picked = bulk.snooze.mapTo(HashSet()) { it.id }
        SnoozeDialog("Snooze ${if (bulk.snooze.size == 1) "1 thread" else "${bulk.snooze.size} threads"}",
            enabled = writable && state.threadActionsConfigured && bulk.snooze.isNotEmpty(), onDismiss = { bulkSnoozing = false }) { until ->
            // The date and time pickers call this long after the dialog closed: resolve the picked ids against the state now.
            val now = liveState
            if (now.environment?.id == environment) write(actionWrites(environment, now.threads.filter { it.id in picked }, ThreadAction.Snooze, until))
        }
    }
    if (snoozingGroup.isNotEmpty()) {
        val picked = snoozingGroup.toSet()
        SnoozeDialog("Snooze group", enabled = writable && state.threadActionsConfigured, onDismiss = { snoozingGroup = emptyList() }) { until ->
            val now = liveState
            if (now.environment?.id != environment) return@SnoozeDialog
            val members = groupSnoozeMembers(now.threads, environment, snoozingGroupId, picked)
            val blocked = groupSnoozeBlocked(members)
            if (blocked != null) snoozeBlocked = blocked else write(actionWrites(environment, members, ThreadAction.Snooze, until))
        }
    }
    snoozeBlocked?.let { GroupSnoozeBlockedDialog(it) { snoozeBlocked = null } }
    if (addingToGroup) {
        AddToGroupDialog(listedThreadGroups(state.threads), enabled = groupsWritable && chosen.isNotEmpty(), onDismiss = { addingToGroup = false }) { group ->
            addingToGroup = false
            write(joinThreadGroupWrites(environment, chosen, group))
        }
    }
    val renamed = renamingGroup?.let { groupId -> threadGroupMembers(state.threads, groupId).firstOrNull()?.group }
    if (renamed != null) RenameGroupDialog(renamed.name, groupsWritable, onDismiss = { renamingGroup = null }) { name ->
        renamingGroup = null
        write(renameThreadGroupWrites(environment, state.threads, renamed.id, name))
    }
    val ungrouped = ungrouping?.let { groupId -> threadGroupMembers(state.threads, groupId) }.orEmpty()
    ungrouped.firstOrNull()?.group?.let { group ->
        UngroupDialog(group.name, ungrouped.size, groupsWritable, onDismiss = { ungrouping = null }) {
            ungrouping = null
            write(leaveThreadGroupWrites(environment, ungrouped))
        }
    }
}
