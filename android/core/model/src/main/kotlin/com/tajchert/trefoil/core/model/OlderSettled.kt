package com.tajchert.trefoil.core.model

import java.time.Instant

/**
 * Where a slim shell (`omitOlderSettled`, servers advertising `shellOlderSettled`) cut settled threads, and how many it
 * left out per project (T3 `OrchestrationV2OlderSettledThreads`). [counts] holds every older settled thread per project,
 * sent or not; [pages] the older threads read so far per scope (a project id, or null for every project). Null on
 * [ClientState.olderSettled] when the shell holds every settled thread (older servers, or before a slim snapshot).
 * [familiesRead] holds the threads whose family was read for this snapshot: a slim shell also leaves idle subagents out,
 * so a child missing from the rows is only known to be gone when its parent is in here.
 */
data class OlderSettledThreads(
    val before: String,
    val beforeMillis: Long,
    val counts: Map<String, Int> = emptyMap(),
    val pages: Map<String?, OlderSettledPages> = emptyMap(),
    val familiesRead: Set<String> = emptySet(),
) {
    /** Where listing stops for [projectId]'s scope: the scope's frontier, the cut until its first page. Null: all loaded. */
    fun frontier(projectId: String?): OlderSettledCursor? =
        pages[projectId].let { if (it == null) OlderSettledCursor(before, beforeMillis) else it.frontier }

    /**
     * Whether "Load older threads" applies to [projectId]'s scope: a failed page can be retried, or the scope has a
     * frontier and either the counts name threads not held or held rows wait below the frontier ([hidden]). Counts lag
     * (T3 `wantedOlderSettledPages` never gates on them), so held rows below the frontier always keep the row: they are
     * listed once the page that reaches them loads, never stranded.
     */
    fun canLoadMore(projectId: String?, threads: List<ThreadSummary>): Boolean {
        val scope = pages[projectId]
        if (scope?.status == OlderSettledStatus.Failed) return true
        return frontier(projectId) != null && (unloaded(projectId, threads) > 0 || hidden(projectId, threads) > 0)
    }

    /** Held older settled rows of [projectId]'s scope that sort below its frontier, so the Settled shelf does not list them yet. */
    fun hidden(projectId: String?, threads: List<ThreadSummary>): Int =
        threads.count { !it.archived && it.archivedAt == null && (projectId == null || it.projectId == projectId) && isOlderSettledThread(it, beforeMillis) && !listsSettled(it, projectId) }

    /**
     * T3 `unloadedOlderSettledCount`: the server's older counts in [projectId]'s scope minus the older rows [threads]
     * holds there. Zero once the scope read its last page (counts can lag a removal).
     */
    fun unloaded(projectId: String?, threads: List<ThreadSummary>): Int {
        val scope = pages[projectId]
        if (scope != null && scope.frontier == null && scope.status == OlderSettledStatus.Ready) return 0
        val counted = if (projectId == null) counts.values.sum() else counts[projectId] ?: 0
        val held = threads.count { !it.archived && it.archivedAt == null && (projectId == null || it.projectId == projectId) && isOlderSettledThread(it, beforeMillis) }
        return maxOf(0, counted - held)
    }

    /**
     * T3 `isListedSettledThread`: the Settled shelf lists a row only at or above its scope's frontier, so rows that sort
     * below threads not loaded yet wait for the page that holds them and the list stays a correct prefix.
     */
    fun listsSettled(thread: ThreadSummary, projectId: String?): Boolean {
        val frontier = frontier(projectId) ?: return true
        val settled = olderSettledMillis(thread.settledAt) ?: return true
        if (settled < frontier.settledAtMillis) return false
        return !(frontier.threadId != null && settled == frontier.settledAtMillis && thread.id > frontier.threadId)
    }
}

/** T3 `OrchestrationV2OlderSettledCursor`: below this settle time, then after this id (a cursor without an id is strict). */
data class OlderSettledCursor(val settledAt: String, val settledAtMillis: Long, val threadId: String? = null)

/** The older pages read for one scope. [frontier] null: every older thread of the scope is loaded. */
data class OlderSettledPages(val frontier: OlderSettledCursor?, val status: OlderSettledStatus = OlderSettledStatus.Ready, val loaded: Int = 0)

enum class OlderSettledStatus { Ready, Loading, Failed }

/** T3 `isOlderSettledThreadShell`: a settled, listed top-level thread (not delegated from a linked environment) settled before [beforeMillis]. */
fun isOlderSettledThread(thread: ThreadSummary, beforeMillis: Long): Boolean =
    thread.relationshipToParent != "subagent" && !thread.sideChat && !thread.workflowStep && thread.delegatedFrom == null &&
        thread.settledOverride == "settled" && (olderSettledMillis(thread.settledAt)?.let { it < beforeMillis } ?: false)

fun olderSettledMillis(value: String?): Long? = value?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }
