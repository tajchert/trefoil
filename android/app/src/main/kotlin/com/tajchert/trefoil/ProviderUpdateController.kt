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
    val updateFinishedAt: String? = null,
    /** The latest version could not be looked up and no usable update is known from before. */
    val checkFailed: Boolean = false,
)

/** What the controller knows about an update it sent for [AgentUpdateRow.instanceId]. */
sealed interface AgentRun {
    data object Sending : AgentRun
    data object Succeeded : AgentRun
    data class Failed(val message: String) : AgentRun
    /** The reply was lost or timed out after the request went out; [sentAt] (ISO instant) tells the server's later result from an old one. */
    data class Unknown(val sentAt: String) : AgentRun
}

/**
 * What to show for [run] on [row]: an [AgentRun.Unknown] follows the catalog (still running, or a terminal state finished after the send)
 * and only says the outcome is unknown while the catalog has nothing newer. Other runs show as they are.
 */
fun resolveRun(run: AgentRun?, row: AgentUpdateRow): AgentRun? {
    if (run !is AgentRun.Unknown) return run
    if (row.active) return AgentRun.Sending
    val finished = row.updateFinishedAt?.let { runCatching { java.time.Instant.parse(it) }.getOrNull() }
    val sent = runCatching { java.time.Instant.parse(run.sentAt) }.getOrNull()
    if (finished != null && sent != null && finished.isAfter(sent)) when (row.updateStatus) {
        "succeeded" -> return AgentRun.Succeeded
        "failed", "unchanged" -> return AgentRun.Failed(row.updateMessage ?: "Provider update failed.")
    }
    return run
}

data class ProviderUpdateViewState(val environmentId: String? = null, val runs: Map<String, AgentRun> = emptyMap(), val updatingAll: Boolean = false) {
    val sending: Boolean get() = runs.values.any { it is AgentRun.Sending }
}

/** Upstream `isProviderUpdateCandidate`: enabled, behind a latest version that is not known broken or unsupported. */
private fun ProviderInstance.isCandidate() = enabled && versionAdvisory?.isBehind == true && versionAdvisory?.latestVersion != null &&
    latestVersionCompatibility != "broken" && latestVersionCompatibility != "unsupported"

/** T3 `providerUpdateCheckFailed`: an update known from before still counts unless that release is broken or unsupported. */
private fun ProviderInstance.lookupFailed() = versionAdvisory?.checkFailed == true && (versionAdvisory?.isBehind != true ||
    latestVersionCompatibility == "broken" || latestVersionCompatibility == "unsupported")

/** Upstream `chooseRepresentativeProvider`: the default instance (id equals driver), else the most recently checked. */
private fun representative(instances: List<ProviderInstance>): ProviderInstance =
    instances.firstOrNull { it.instanceId == it.driver } ?: instances.maxByOrNull { it.versionAdvisory?.checkedAt.orEmpty() } ?: instances.first()

/**
 * The agents of a machine that an update card shows (upstream `collectProviderUpdateCandidates`, one per driver): enabled agents behind their
 * latest version, agents whose updatable CLI could not be checked, plus agents with an update running or one this app sent ([runs], keyed by driver, so its result can be read and dismissed).
 */
fun agentUpdateRows(providers: List<ProviderInstance>, runs: Map<String, AgentRun> = emptyMap()): List<AgentUpdateRow> =
    providers.groupBy { it.driver }.mapNotNull { (driver, all) ->
        val enabled = all.filter { it.enabled }
        val candidates = enabled.filter { it.isCandidate() }
        val active = enabled.any { it.updateState?.isActive == true }
        // Upstream `uncheckedProviderNames`: only an agent this app could otherwise update is worth a line.
        val unchecked = enabled.filter { it.versionAdvisory?.canUpdate == true && it.lookupFailed() }
        val rep = representative(candidates.ifEmpty {
            (if (driver in runs) enabled else enabled.filter { it.updateState?.isActive == true }).ifEmpty { unchecked }.ifEmpty { return@mapNotNull null }
        })
        val advisory = rep.versionAdvisory
        // Upstream `hasOneClickUpdateProviderCandidate`: the rep can update, and every behind instance of the driver can and uses one command.
        val oneClick = rep.isCandidate() && !active && advisory?.canUpdate == true &&
            candidates.all { it.versionAdvisory?.canUpdate == true } && candidates.mapTo(HashSet()) { it.versionAdvisory?.updateCommand }.size == 1
        AgentUpdateRow(driver, rep.instanceId, providerDisplayName(rep), advisory?.currentVersion, advisory?.latestVersion.takeUnless { rep.lookupFailed() }, rep.isCandidate(),
            advisory?.updateCommand?.takeIf { it.isNotBlank() }, oneClick, active, rep.updateState?.status, rep.updateState?.message, rep.updateState?.output, rep.updateState?.finishedAt,
            checkFailed = rep.lookupFailed())
    }.sortedBy { it.name.lowercase() }

internal const val AGENT_UPDATE_UNCERTAIN_MESSAGE = "The update may have started. Check the agent's version before trying again."

/**
 * Updates the agent CLIs (Codex, Claude, ...) on the connected machine. Every request goes through [track] (a counted mutation), is sent once
 * and is never replayed: a send whose outcome is unknown ends as a failure that says so. Only a live, current machine whose session may manage
 * providers is updated; one request at a time (the server queues, the buttons wait).
 */
class ProviderUpdateController(
    private val scope: CoroutineScope,
    private val client: TrefoilClient,
    private val track: suspend (suspend () -> Unit) -> Unit = { it() },
    private val now: () -> java.time.Instant = { java.time.Instant.now() },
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

    /** Update the [instanceIds] the user confirmed ("Update all"), one request after the other; each is checked again right before its send. */
    fun updateAll(instanceIds: List<String>) = start(instanceIds, all = true)

    /** Clears a finished result of [driver]. */
    fun dismiss(driver: String) = _state.update { s -> if (s.runs[driver] is AgentRun.Sending) s else s.copy(runs = s.runs - driver) }

    private fun start(only: List<String>, all: Boolean) {
        val current = client.state.value
        val environmentId = current.environment?.id ?: return
        if (current.connection != ConnectionStatus.Connected || !current.shellLive || !current.canManageProviders) return
        if (_state.value.sending || worker?.isActive == true) return
        val rows = agentUpdateRows(current.providers, _state.value.runs)
        if (rows.any { it.active }) return
        val targets = rows.filter { it.oneClick && it.instanceId in only }
        if (targets.isEmpty()) return
        _state.value = ProviderUpdateViewState(environmentId, targets.associate { it.driver to AgentRun.Sending }, updatingAll = all)
        worker = scope.launch {
            for (row in targets) {
                if (!stillLive(environmentId)) { finish(row.driver, AgentRun.Failed("Disconnected before the update was sent.")); continue }
                // The catalog moves while earlier agents update: one that is no longer offerable is skipped without a word.
                val fresh = agentUpdateRows(client.state.value.providers, _state.value.runs).firstOrNull { it.driver == row.driver }
                if (fresh == null || !fresh.oneClick || fresh.instanceId != row.instanceId) { _state.update { it.copy(runs = it.runs - row.driver) }; continue }
                finish(row.driver, send(environmentId, row))
            }
            // Switched machines during the sends: the results are about the old one.
            if (client.state.value.environment?.id != environmentId) _state.value = ProviderUpdateViewState()
            else _state.update { it.copy(updatingAll = false) }
        }
    }

    private fun stillLive(environmentId: String): Boolean {
        val current = client.state.value
        return current.environment?.id == environmentId && current.connection == ConnectionStatus.Connected && current.shellLive && current.canManageProviders
    }

    private fun finish(driver: String, run: AgentRun) = _state.update { it.copy(runs = it.runs + (driver to run)) }

    /** The client returns normally only for a succeeded update; its reason (or an unknown outcome) comes as an exception. */
    private suspend fun send(environmentId: String, row: AgentUpdateRow): AgentRun {
        val sentAt = now().toString()
        try {
            track { client.updateProvider(environmentId, row.driver, row.instanceId) }
        } catch (error: CancellationException) { throw error }
        catch (_: UncertainOutcomeException) { return AgentRun.Unknown(sentAt) }
        catch (error: Exception) { return AgentRun.Failed(error.message ?: "Provider update failed.") }
        return AgentRun.Succeeded
    }
}
