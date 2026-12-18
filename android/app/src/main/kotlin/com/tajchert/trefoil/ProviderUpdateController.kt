/* Agent update gating and "Update all" semantics adapted from T3 Code `ProviderUpdateLaunchNotification.logic.ts`
 * and `ProviderUpdatesAction.tsx` (MIT). Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil

import com.tajchert.trefoil.core.model.ConnectionStatus
import com.tajchert.trefoil.core.model.ProviderInstance
import com.tajchert.trefoil.core.model.TrefoilClient
import com.tajchert.trefoil.core.model.UncertainOutcomeException
import com.tajchert.trefoil.ui.providerDisplayName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** One agent (a provider driver) on the connected machine, as the update card lists it. [instanceId] is the instance the server is asked to update. */
data class AgentUpdateRow(
    val driver: String,
    val instanceId: String,
    val name: String,
    val currentVersion: String?,
    val latestVersion: String?,
    /** A newer version exists (server advisory `behind_latest`). */
    val behind: Boolean,
    /** Shown selectable with a Copy button; never run by the app. */
    val updateCommand: String?,
    /** The server can install it itself (`canUpdate`, and every behind instance of the driver agrees on the command) and nothing is running for the driver. */
    val oneClick: Boolean,
    /** An update of this driver is queued or running on the server. */
    val active: Boolean,
    val updateStatus: String?,
    val updateMessage: String?,
    val updateOutput: String?,
)

/** What the controller knows about an update it sent for [AgentUpdateRow.instanceId]. */
sealed interface AgentRun {
    data object Sending : AgentRun
    data object Succeeded : AgentRun
    data class Failed(val message: String) : AgentRun
}

data class ProviderUpdateViewState(val environmentId: String? = null, val runs: Map<String, AgentRun> = emptyMap(), val updatingAll: Boolean = false) {
    val sending: Boolean get() = runs.values.any { it is AgentRun.Sending }
}

private fun ProviderInstance.isCandidate() = enabled && versionAdvisory?.isBehind == true && versionAdvisory?.latestVersion != null

/** Upstream `chooseRepresentativeProvider`: the default instance (id equals driver), else the most recently checked. */
private fun representative(instances: List<ProviderInstance>): ProviderInstance =
    instances.firstOrNull { it.instanceId == it.driver } ?: instances.maxByOrNull { it.versionAdvisory?.checkedAt.orEmpty() } ?: instances.first()

/**
 * The agents of a machine that an update card shows (upstream `collectProviderUpdateCandidates`, one per driver): enabled agents behind their
 * latest version, plus agents with an update running or one this app sent ([runs], so its result can be read and dismissed).
 */
fun agentUpdateRows(providers: List<ProviderInstance>, runs: Map<String, AgentRun> = emptyMap()): List<AgentUpdateRow> =
    providers.groupBy { it.driver }.mapNotNull { (driver, all) ->
        val enabled = all.filter { it.enabled }
        val candidates = enabled.filter { it.isCandidate() }
        val active = enabled.any { it.updateState?.isActive == true }
        val rep = representative(candidates.ifEmpty { enabled.filter { it.updateState?.isActive == true || it.instanceId in runs }.ifEmpty { return@mapNotNull null } })
        val advisory = rep.versionAdvisory
        // Upstream `hasOneClickUpdateProviderCandidate`: the rep can update, and every behind instance of the driver can and uses one command.
        val oneClick = rep.isCandidate() && !active && advisory?.canUpdate == true &&
            candidates.all { it.versionAdvisory?.canUpdate == true } && candidates.mapTo(HashSet()) { it.versionAdvisory?.updateCommand }.size == 1
        AgentUpdateRow(driver, rep.instanceId, providerDisplayName(rep), advisory?.currentVersion, advisory?.latestVersion, rep.isCandidate(),
            advisory?.updateCommand?.takeIf { it.isNotBlank() }, oneClick, active, rep.updateState?.status, rep.updateState?.message, rep.updateState?.output)
    }.sortedBy { it.name.lowercase() }

internal const val AGENT_UPDATE_SETTLE_MS = 5_000L
internal const val AGENT_UPDATE_UNCERTAIN_MESSAGE = "The update may have started. Check the agent's version before trying again."
internal const val AGENT_UPDATE_UNFINISHED_MESSAGE = "Provider update did not finish."

/**
 * Updates the agent CLIs (Codex, Claude, ...) on the connected machine. Every request goes through [track] (a counted mutation), is sent once
 * and is never replayed: a send whose outcome is unknown ends as a failure that says so. Only a live, current machine whose session may manage
 * providers is updated; one request at a time (the server queues, the buttons wait).
 */
class ProviderUpdateController(
    private val scope: CoroutineScope,
    private val client: TrefoilClient,
    private val track: suspend (suspend () -> Unit) -> Unit = { it() },
    private val settleMillis: Long = AGENT_UPDATE_SETTLE_MS,
) {
    private val _state = MutableStateFlow(ProviderUpdateViewState())
    val state: StateFlow<ProviderUpdateViewState> = _state.asStateFlow()
    private var worker: Job? = null

    init {
        // A result is about one machine; switching drops it (a send in flight keeps its own scope and finishes).
        scope.launch {
            client.state.map { it.environment?.id }.distinctUntilChanged().collect { id ->
                val shown = _state.value.environmentId
                if (shown != null && id != shown && !_state.value.sending) _state.value = ProviderUpdateViewState()
            }
        }
    }

    /** Update one agent. Ignored unless it is offerable one-click now. The UI confirms first. */
    fun update(instanceId: String) = start(listOf(instanceId), all = false)

    /** Update every offerable agent, one request after the other (upstream "Update all": all one-click candidates of the machine). */
    fun updateAll() = start(null, all = true)

    /** Clears a finished result. */
    fun dismiss(instanceId: String) = _state.update { s -> if (s.runs[instanceId] is AgentRun.Sending) s else s.copy(runs = s.runs - instanceId) }

    private fun start(only: List<String>?, all: Boolean) {
        val current = client.state.value
        val environmentId = current.environment?.id ?: return
        if (current.connection != ConnectionStatus.Connected || !current.shellLive || !current.canManageProviders) return
        if (_state.value.sending || worker?.isActive == true) return
        val rows = agentUpdateRows(current.providers, _state.value.runs)
        if (rows.any { it.active }) return
        val targets = rows.filter { it.oneClick && (only == null || it.instanceId in only) }
        if (targets.isEmpty()) return
        _state.value = ProviderUpdateViewState(environmentId, targets.associate { it.instanceId to AgentRun.Sending }, updatingAll = all)
        worker = scope.launch {
            for (row in targets) {
                if (!stillLive(environmentId)) { finish(row.instanceId, AgentRun.Failed("Disconnected before the update was sent.")); continue }
                finish(row.instanceId, send(environmentId, row))
            }
            _state.update { it.copy(updatingAll = false) }
        }
    }

    private fun stillLive(environmentId: String): Boolean {
        val current = client.state.value
        return current.environment?.id == environmentId && current.connection == ConnectionStatus.Connected && current.shellLive && current.canManageProviders
    }

    private fun finish(instanceId: String, run: AgentRun) = _state.update { it.copy(runs = it.runs + (instanceId to run)) }

    private suspend fun send(environmentId: String, row: AgentUpdateRow): AgentRun {
        try {
            track { client.updateProvider(environmentId, row.driver, row.instanceId) }
        } catch (error: CancellationException) { throw error }
        catch (_: UncertainOutcomeException) { return AgentRun.Failed(AGENT_UPDATE_UNCERTAIN_MESSAGE) }
        catch (error: Exception) { return AgentRun.Failed(error.message ?: "Provider update failed.") }
        // The refreshed providers arrive through the catalog; upstream reads the instance's update state from the reply.
        val settled = withTimeoutOrNull(settleMillis) {
            client.state.map { s -> s.providers.firstOrNull { it.instanceId == row.instanceId } }
                .first { p -> p != null && p.updateState?.status.let { it == "succeeded" || it == "failed" || it == "unchanged" } }
        } ?: client.state.value.providers.firstOrNull { it.instanceId == row.instanceId }
        val status = settled?.updateState
        return when {
            status?.status == "succeeded" -> AgentRun.Succeeded
            status != null && status.isActive -> AgentRun.Succeeded // accepted and still being applied; the row follows the catalog
            status != null && status.status != "idle" -> AgentRun.Failed(status.message ?: AGENT_UPDATE_UNFINISHED_MESSAGE)
            settled != null && settled.versionAdvisory?.isBehind == false -> AgentRun.Succeeded
            else -> AgentRun.Failed(status?.message ?: AGENT_UPDATE_UNFINISHED_MESSAGE)
        }
    }
}
