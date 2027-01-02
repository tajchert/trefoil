/* Subagent roster and row presentation adapted from T3 Code client-runtime
 * (state/threadSubagents.ts, state/subagentDisplay.ts), shared/orchestrationTiming.ts and
 * mobile features/threads (threadAgentsPresentation.ts, subagent-card-presentation.ts) (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.ui

import com.tajchert.trefoil.core.model.ClientState
import com.tajchert.trefoil.core.model.ConnectionStatus
import com.tajchert.trefoil.core.model.ConversationRun
import com.tajchert.trefoil.core.model.ModelOption
import com.tajchert.trefoil.core.model.ModelOptionDescriptor
import com.tajchert.trefoil.core.model.ProviderInstance
import com.tajchert.trefoil.core.model.Subagent
import com.tajchert.trefoil.core.model.ThreadSummary
import com.tajchert.trefoil.core.model.isSubagentActiveStatus
import com.tajchert.trefoil.core.model.isSubagentTerminalStatus

/** T3 `deriveThreadTurnSubagents` result: "this turn's agents". */
internal data class SubagentRoster(
    val runId: String?,
    val turnActive: Boolean,
    val latestTurn: Boolean,
    val subagents: List<Subagent>,
    val liveCount: Int,
    val settledCount: Int,
)

/** T3 `resolveSubagentPillSegment`: `"2/5"` while live, else `"5 done"`. */
internal data class SubagentPill(val label: String, val accessibilityLabel: String)

internal enum class SubagentTone { Working, Completed, Failed, Stopped }

private val ACTIVE_RUN_STATUSES = setOf("preparing", "starting", "running", "waiting")
private val REASONING_EFFORT_OPTION_IDS = listOf("reasoningEffort", "effort", "reasoning", "variant", "reasoning_effort", "thinking_level")
private const val PROMPT_TITLE_LIMIT = 80
private const val DETAIL_LIMIT = 280

/** A thread on another machine the captain took over: its own until given back, whichever turn last used it. */
private val Subagent.isHeldThread: Boolean get() = remoteChild?.claimId != null

private fun subagentOrderKey(subagent: Subagent): Long = validThreadInstant(subagent.startedAt ?: subagent.updatedAt) ?: 0L

/**
 * The ids of the threads listed for the open thread's environment (archived and deleted ones left out), or null while they are not
 * known to be complete: offline or replaying, or a slim shell (which leaves idle subagents out) before the open thread's
 * family was read. T3 `childShellsComplete`.
 */
internal fun completeShellThreadIds(state: ClientState): Set<String>? {
    val open = state.selectedThreadId ?: return null
    if (state.connection != ConnectionStatus.Connected || !state.shellLive) return null
    if (state.familiesRead?.contains(open) == false) return null
    return state.threads.mapNotNullTo(HashSet()) { thread -> thread.id.takeIf { !thread.archived && thread.archivedAt == null && thread.deletedAt == null } }
}

/** T3 `selectLatestSubagentsByChildThread`: whether [next] replaces [previous] as the row of the child thread both ran in. */
private fun replacesLocal(previous: Subagent, next: Subagent): Boolean {
    fun running(s: Subagent) = s.isActive && s.status != "pending"
    if (running(previous) != running(next)) return running(next)
    return subagentOrderKey(next) >= subagentOrderKey(previous)
}

/** T3 `isPreferredRemoteSubagent`. */
private fun replacesRemote(previous: Subagent, next: Subagent): Boolean {
    fun rank(s: Subagent) = if (!s.isActive) 0 else if (s.status == "pending") 1 else 2
    return compareValuesBy(next, previous, { rank(it) }, { subagentOrderKey(it) }, { validThreadInstant(it.updatedAt) ?: 0L }, { it.id }) >= 0
}

/** T3 `deduplicateSubagentsByThread`: one row per child thread, here or on a linked machine; agents without one all stay. */
private fun onePerChildThread(subagents: List<Subagent>): List<Subagent> {
    val kept = LinkedHashMap<Any, Subagent>()
    subagents.forEachIndexed { index, next ->
        val child = next.childThreadId?.takeIf { it.isNotBlank() }
        val remote = next.remoteChild
        val key: Any = child ?: remote?.let { it.environmentId to it.threadId } ?: index
        val previous = kept[key]
        if (previous == null || (if (child != null) replacesLocal(previous, next) else replacesRemote(previous, next))) kept[key] = next
    }
    return kept.values.toList()
}

/**
 * Port of `deriveThreadTurnSubagents`; null when the list is empty. [shellThreadIds] (see [completeShellThreadIds]) hides
 * settled agents whose child thread was archived or deleted; null hides nothing.
 */
internal fun subagentRoster(runs: List<ConversationRun>, subagents: List<Subagent>, shellThreadIds: Set<String>? = null): SubagentRoster? {
    val rolledBack = runs.filter { it.status == "rolled_back" }.map { it.id }.toSet()
    fun gone(s: Subagent) = shellThreadIds != null && !s.childThreadId.isNullOrBlank() && s.childThreadId !in shellThreadIds && !s.isActive
    val eligible = subagents.filter { (it.runId == null || it.runId !in rolledBack) && !gone(it) }
    val first = eligible.firstOrNull() ?: return null
    val activeRun = runs.lastOrNull { it.status in ACTIVE_RUN_STATUSES }
    fun updated(s: Subagent) = validThreadInstant(s.updatedAt) ?: 0L
    val latestUpdated = eligible.fold(first) { latest, s -> if (updated(s) > updated(latest)) s else latest }
    // Ordinal, not list position: a reordered queue can leave runs out of order. Queued and never-started runs replace nothing.
    val latestStartedRun = runs.fold<ConversationRun, ConversationRun?>(null) { latest, run ->
        if (run.startedAt != null && run.id !in rolledBack && (latest == null || (run.ordinal ?: 0) > (latest.ordinal ?: 0))) run else latest
    }
    val latestStartedRunHasAgents = latestStartedRun != null && eligible.any { it.runId == latestStartedRun.id }
    val runId = activeRun?.id ?: if (latestStartedRunHasAgents) latestStartedRun?.id else latestUpdated.runId
    val roster = onePerChildThread(eligible.filter { it.runId == runId || it.isActive || it.workflow != null || it.isHeldThread })
        .sortedWith(compareBy<Subagent> { !it.isActive }.thenBy { subagentOrderKey(it) }.thenBy { it.id })
    if (roster.isEmpty()) return null
    val live = roster.count { it.isActive }
    val settled = roster.count { !it.isActive && it.isTerminal }
    return SubagentRoster(runId, activeRun != null, runId == null || latestStartedRun == null || runId == latestStartedRun.id, roster, live, settled)
}

/** Port of `resolveSubagentPillSegment`; null when the entry point should be hidden. */
internal fun subagentPill(roster: SubagentRoster?): SubagentPill? {
    if (roster == null) return null
    // Finished agents stay reachable until a later turn replaces them; workflows and threads a captain holds always stay reachable.
    if (!roster.turnActive && !roster.latestTurn && roster.liveCount == 0 && roster.subagents.none { it.workflow != null || it.isHeldThread }) return null
    if (roster.liveCount > 0) {
        val (live, total) = workingAgentCounts(roster.subagents)
        return SubagentPill("$live/$total", "$live of $total agents working")
    }
    return SubagentPill("${roster.settledCount} done", "${roster.settledCount} ${if (roster.settledCount == 1) "agent" else "agents"} done")
}

/**
 * Working and total agents for the pill: a running workflow counts as its agents (T3 `countWorkflowAgents`), and as
 * one between phases. A member that also has a row of its own is counted once.
 */
private fun workingAgentCounts(subagents: List<Subagent>): Pair<Int, Int> {
    val members = subagents.filter { it.isActive }.flatMap { it.workflow?.agents.orEmpty() }.mapNotNullTo(HashSet()) { it.childThreadId }
    var live = 0
    var total = 0
    for (subagent in subagents) {
        if (subagent.childThreadId in members && subagent.workflow == null) continue
        val agents = subagent.workflow?.takeIf { subagent.isActive }?.agents
        if (agents == null) {
            if (subagent.isActive) live++
            total++
        } else {
            live += maxOf(1, agents.count { it.state == "queued" || (it.state == "running" && !it.stopped) })
            total += maxOf(1, agents.size)
        }
    }
    return live to total
}

private val SUBAGENT_PREFIX = Regex("^Subagent:\\s*", RegexOption.IGNORE_CASE)
private val ROOT_PATH = Regex("^/root/(?:[^/]+/)*([^/]+)/?$")

internal fun formatSubagentDisplayTitle(title: String): String {
    val display = title.replace(SUBAGENT_PREFIX, "")
    val name = ROOT_PATH.find(display)?.groupValues?.get(1) ?: return display
    val words = name.replace(Regex("[_\\s]+"), " ").trim()
        .replace(Regex("(^|\\s)\\S")) { it.value.uppercase() }
    return words.ifEmpty { display }
}

/** `rowTitle` + `formatSubagentDisplayTitle`: title, else prompt (80 chars), else "Subagent". */
internal fun subagentRowTitle(subagent: Subagent): String {
    subagent.title?.trim()?.takeIf { it.isNotEmpty() }?.let { return formatSubagentDisplayTitle(it) }
    val prompt = subagent.prompt.trim()
    if (prompt.isEmpty()) return "Subagent"
    return if (prompt.length > PROMPT_TITLE_LIMIT) prompt.take(PROMPT_TITLE_LIMIT - 3) + "..." else prompt
}

/** Working / Waiting / Idle / Completed / Failed / Cancelled / Interrupted; unknown -> "Stopped". */
internal fun subagentStatusLabel(status: String): String = when (status) {
    "pending", "running" -> "Working"; "waiting" -> "Waiting"; "idle" -> "Idle"; "completed" -> "Completed"
    "failed" -> "Failed"; "cancelled" -> "Cancelled"; "interrupted" -> "Interrupted"; else -> "Stopped"
}

internal fun subagentTone(status: String): SubagentTone = when {
    isSubagentActiveStatus(status) -> SubagentTone.Working
    status == "completed" -> SubagentTone.Completed
    status == "failed" -> SubagentTone.Failed
    else -> SubagentTone.Stopped
}

private val WHITESPACE = Regex("[\\s\\u00A0]+")
private val MD_LINK = Regex("!?\\[([^\\]]+)\\]\\((?:\\\\.|[^\\\\()]|\\((?:\\\\.|[^\\\\()])*\\))*\\)")
private val LIST_BULLET = Regex("^[ \\t]*[-*][ \\t]+", RegexOption.MULTILINE)

/** T3 `subagentDetailPreview`: result for terminal agents, progress otherwise; whitespace-collapsed, capped at 280 chars. */
private fun subagentDetailPreview(subagent: Subagent): String? {
    val terminal = isSubagentTerminalStatus(subagent.status)
    val preferred = if (terminal) subagent.result else subagent.progress
    val fallback = if (terminal) subagent.progress else subagent.result
    val detail = (preferred?.trimStart()?.takeIf { it.isNotEmpty() } ?: fallback?.trimStart() ?: "").trimEnd().replace(WHITESPACE, " ")
    if (detail.length <= DETAIL_LIMIT) return detail.ifEmpty { null }
    var end = DETAIL_LIMIT
    if (detail[end - 1].isHighSurrogate() && detail[end].isLowSurrogate()) end -= 1
    return detail.substring(0, end).trimEnd() + "\u2026"
}

/** `subagentDetailPreview` then `subagentCardDetail`; null when nothing to show. */
internal fun subagentDetail(subagent: Subagent): String? {
    val detail = subagentDetailPreview(subagent)
    if (detail.isNullOrEmpty() || Regex("^Child task ended with status\\b", RegexOption.IGNORE_CASE).containsMatchIn(detail)) return null
    return detail.replace(MD_LINK, "\$1").replace("`", "").replace(LIST_BULLET, "").replace(WHITESPACE, " ").trim().ifEmpty { null }
}

/** `deriveSubagentElapsedMs`: null without `startedAt`; live agents run to [now]; 0 -> null. */
internal fun subagentElapsedMs(subagent: Subagent, now: Long): Long? {
    val start = validThreadInstant(subagent.startedAt) ?: return null
    val end = if (subagent.isActive) now else validThreadInstant(subagent.completedAt) ?: return null
    return (end - start).coerceAtLeast(0).takeIf { it > 0 }
}

/** `formatDuration`: `"350ms"`, `"1.2s"`, `"42s"`, `"1h 2m 3s"` style. */
internal fun formatSubagentDuration(elapsedMillis: Long): String {
    if (elapsedMillis < 0) return "0ms"
    if (elapsedMillis < 1_000) return "${maxOf(1L, elapsedMillis)}ms"
    if (elapsedMillis < 10_000) {
        val tenths = Math.round(elapsedMillis / 100.0)
        return if (tenths % 10 == 0L) "${tenths / 10}s" else "${tenths / 10}.${tenths % 10}s"
    }
    // Choose the unit after rounding so 59.5 seconds never renders as "60s".
    val total = Math.round(elapsedMillis / 1_000.0)
    if (total < 60) return "${total}s"
    return listOf(total / 3_600 to "h", total % 3_600 / 60 to "m", total % 60 to "s").filter { it.first > 0 }.joinToString(" ") { "${it.first}${it.second}" }
}

/** "Provider · Model · Effort" with catalog labels; null when nothing is known. */
internal fun subagentModelLine(subagent: Subagent, providers: List<ProviderInstance>, models: List<ModelOption>): String? {
    val provider = listOfNotNull(subagent.providerInstanceId, subagent.selectionInstanceId).firstNotNullOfOrNull { id -> providers.firstOrNull { it.instanceId == id } }
    val selectionModel = subagent.selectionModel?.trim()?.takeIf { it.isNotEmpty() }
    val slug = subagent.model?.trim()?.takeIf { it.isNotEmpty() } ?: selectionModel
    val instanceIds = listOfNotNull(subagent.selectionInstanceId, subagent.providerInstanceId)
    val modelLabel = slug?.let { s -> models.firstOrNull { it.instanceId in instanceIds && it.model == s }?.label?.takeIf { it.isNotBlank() } ?: s }
    // The selection's effort only describes the reported model when both name the same one.
    val effort = if (slug != null && selectionModel == slug) {
        REASONING_EFFORT_OPTION_IDS.firstNotNullOfOrNull { subagent.selectionOptions[it]?.trim()?.takeIf { v -> v.isNotEmpty() } }
            ?.replaceFirstChar { it.uppercase() }
    } else null
    return listOfNotNull(provider?.let(::providerDisplayName), modelLabel, effort).filter { it.isNotEmpty() }.joinToString(" \u00B7 ").ifEmpty { null }
}

private fun shortLine(slug: String, instanceIds: List<String>, options: Map<String, String>, models: List<ModelOption>): String {
    val name = shortModelName(slug, instanceIds, models)
    val (optionId, value) = REASONING_EFFORT_OPTION_IDS.firstNotNullOfOrNull { id -> options[id]?.trim()?.takeIf { it.isNotEmpty() }?.let { id to it } } ?: return name
    val choice = (catalogEntry(slug, instanceIds, models)?.descriptor(optionId) as? ModelOptionDescriptor.Select)?.choices?.firstOrNull { it.id == value }
    return "$name \u00B7 ${choice?.label?.takeIf { it.isNotBlank() } ?: value.replaceFirstChar { it.uppercase() }}"
}

/** "Model \u00B7 Effort" for an agent row; null when no model is known. */
internal fun subagentShortModelLine(subagent: Subagent, models: List<ModelOption>): String? {
    val selectionModel = subagent.selectionModel?.trim()?.takeIf { it.isNotEmpty() }
    val slug = subagent.model?.trim()?.takeIf { it.isNotEmpty() } ?: selectionModel ?: return null
    // The selection's effort only describes the reported model when both name the same one.
    val options = if (selectionModel == slug) subagent.selectionOptions else emptyMap()
    return shortLine(slug, listOfNotNull(subagent.selectionInstanceId, subagent.providerInstanceId), options, models)
}

/** "Model \u00B7 Effort" of a thread's own model selection; null when no model is known. */
internal fun threadShortModelLine(thread: ThreadSummary, models: List<ModelOption>): String? {
    val slug = thread.model?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return shortLine(slug, listOfNotNull(thread.modelInstanceId, thread.providerInstanceId), thread.modelOptions, models)
}

/** The provider mark's driver for [thread]; null when neither instance id resolves. */
internal fun threadProviderDriver(thread: ThreadSummary, providers: List<ProviderInstance>): String? {
    val ids = listOfNotNull(thread.modelInstanceId, thread.providerInstanceId)
    return ids.firstNotNullOfOrNull { id -> providers.firstOrNull { it.instanceId == id }?.driver }
        ?: ids.firstOrNull { providerMonoIcon(it) != null }
}

/** "k/n agents done" for a workflow coordinator; null for plain subagents. */
internal fun subagentWorkflowSummary(subagent: Subagent): String? {
    val agents = subagent.workflow?.agents ?: return null
    return "${agents.count { it.state == "completed" }}/${agents.size} agents done"
}

/**
 * The local child thread a row opens, or null when the row is not tappable. Remote tasks
 * (`remoteChild` without `childThreadId`) are never openable in v1.
 */
internal fun subagentOpenThreadId(subagent: Subagent): String? = subagent.childThreadId?.takeIf { it.isNotBlank() }
