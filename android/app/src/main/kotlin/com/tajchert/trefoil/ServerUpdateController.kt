/* Server update flow adapted from T3 Code `runServerUpdate` (packages/client-runtime/src/state/server.ts) and mobile
 * `SettingsEnvironmentDetailRouteScreen` (MIT). Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil

import com.tajchert.trefoil.core.model.ConnectionStatus
import com.tajchert.trefoil.core.model.ServerLifecycleReady
import com.tajchert.trefoil.core.model.ServerMaintenance
import com.tajchert.trefoil.core.model.ServerReleaseCheck
import com.tajchert.trefoil.core.model.ServerUpdateStage
import com.tajchert.trefoil.core.model.ServerUpdateState
import com.tajchert.trefoil.core.model.TrefoilClient
import com.tajchert.trefoil.core.model.UncertainOutcomeException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What the app did when the controller asked it to bring a machine back. */
enum class ReconnectNudge {
    /** A connect was started. */
    Started,
    /** One is already running; nothing to do. */
    InFlight,
    /** The user has to act first (SSH login prompt, rejected sign-in): never reconnect on their behalf. */
    NeedsUser,
}

/** The update card's state: [update] for the machine it names, and whether the user must reconnect to finish. */
data class ServerUpdateViewState(val update: ServerUpdateState = ServerUpdateState.Idle, val reconnectToFinish: Boolean = false)

internal const val SERVER_UPDATE_RESUME_LIMIT_MS = 32 * 60 * 1000L
internal const val SERVER_UPDATE_NUDGE_INTERVAL_MS = 1_000L
internal const val SERVER_UPDATE_LAUNCHER_MESSAGE = "The service launcher resumed without committing the requested server version."

/**
 * Checks for and installs a T3 Code update on the connected machine. The install request is sent once through [track]
 * (a counted mutation) and never replayed: a send whose outcome is unknown ends as a failure that says so. After the
 * server accepts, the controller keeps the machine connecting (through [nudgeReconnect], every second, up to 32
 * minutes) and succeeds only when the server reports the target version (with an update id: a committed outcome for it).
 */
class ServerUpdateController(
    private val scope: CoroutineScope,
    private val client: TrefoilClient,
    private val track: suspend (suspend () -> Unit) -> Unit = { it() },
    private val nudgeReconnect: (environmentId: String) -> ReconnectNudge = { ReconnectNudge.InFlight },
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    private val resumeLimitMillis: Long = SERVER_UPDATE_RESUME_LIMIT_MS,
    private val nudgeIntervalMillis: Long = SERVER_UPDATE_NUDGE_INTERVAL_MS,
) {
    private val _state = MutableStateFlow(ServerUpdateViewState())
    val state: StateFlow<ServerUpdateViewState> = _state.asStateFlow()
    /** Self-update capabilities of the connected server; null when not connected. */
    val maintenance: StateFlow<ServerMaintenance?> get() = client.serverMaintenance
    private var checking: Job? = null
    private var resuming: Job? = null
    /** The machine whose install request is in flight or being resumed; a second one never starts beside it. */
    private var updating: String? = null

    init {
        // Switching machines drops a result or check that is about another one; a running update keeps being followed.
        scope.launch {
            client.state.map { it.environment?.id }.distinctUntilChanged().collect { id ->
                val shown = _state.value.update.environmentIdOrNull() ?: return@collect
                if (id != null && id != shown && _state.value.update !is ServerUpdateState.Running) reset()
            }
        }
    }

    /** Read-only lookup of the newest release. Never starts an update. */
    fun check() {
        val environmentId = liveEnvironmentId() ?: return
        if (updating != null || _state.value.update is ServerUpdateState.Checking) return
        _state.value = ServerUpdateViewState(ServerUpdateState.Checking(environmentId))
        checking = scope.launch {
            val result = try { ServerUpdateState.Checked(environmentId, client.checkServerRelease(environmentId)) }
            catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                ServerUpdateState.Failed(environmentId, maintenance.value?.serverVersion.orEmpty(), null,
                    error.message ?: "Could not check for updates.")
            }
            _state.update { if (it.update is ServerUpdateState.Checking && it.update.environmentId == environmentId) ServerUpdateViewState(result) else it }
        }
    }

    /** Installs the checked release. Ignored unless the machine is live and may update itself; the UI confirms first. */
    fun update() {
        val checked = _state.value.update as? ServerUpdateState.Checked ?: return
        val target = checked.check.targetVersion ?: return
        val environmentId = checked.environmentId
        val maintenance = maintenance.value
        if (updating != null || liveEnvironmentId() != environmentId || maintenance?.environmentId != environmentId || !maintenance.canSelfUpdate) return
        val from = checked.check.fromVersion
        updating = environmentId
        _state.value = ServerUpdateViewState(ServerUpdateState.Running(environmentId, ServerUpdateStage.Downloading, from, target))
        resuming = scope.launch {
            val accepted = try {
                var result: com.tajchert.trefoil.core.model.ServerUpdateAccepted? = null
                track {
                    result = client.updateServer(environmentId, target, checked.check.targetDatabaseMigration) { stage -> showStage(environmentId, stage) }
                }
                result!!
            } catch (error: CancellationException) { updating = null; throw error }
            catch (_: UncertainOutcomeException) {
                fail(environmentId, from, target, "The update may have started. Check the machine's version before trying again.")
                return@launch
            } catch (error: Exception) {
                fail(environmentId, from, target, error.message ?: "The update failed.")
                return@launch
            }
            _state.value = ServerUpdateViewState(ServerUpdateState.Running(environmentId, ServerUpdateStage.Resuming, from, target, accepted.updateId))
            resume(environmentId, from, target, accepted.updateId)
        }
    }

    /** Clears a finished result (success, failure, an old check). A running update stays. */
    fun dismiss() {
        if (_state.value.update is ServerUpdateState.Running) return
        reset()
    }

    private fun reset() { checking?.cancel(); _state.value = ServerUpdateViewState() }

    private fun showStage(environmentId: String, stage: ServerUpdateStage) = _state.update {
        val running = it.update as? ServerUpdateState.Running
        if (running != null && running.environmentId == environmentId && running.stage != ServerUpdateStage.Resuming) it.copy(update = running.copy(stage = stage)) else it
    }

    private fun fail(environmentId: String, from: String, target: String?, message: String) {
        updating = null
        _state.value = ServerUpdateViewState(ServerUpdateState.Failed(environmentId, from, target, message))
    }

    private suspend fun resume(environmentId: String, from: String, target: String, updateId: String?) {
        val started = now()
        while (now() - started < resumeLimitMillis) {
            val current = client.state.value
            val connectedHere = current.connection == ConnectionStatus.Connected && current.environment?.id == environmentId
            if (connectedHere && current.shellLive) {
                val ready = try { client.serverLifecycleReady(environmentId) } catch (error: CancellationException) { throw error } catch (_: Exception) { null }
                if (ready != null) when (val verdict = verdict(ready, target, updateId)) {
                    is Verdict.Done -> { updating = null; _state.value = ServerUpdateViewState(ServerUpdateState.Succeeded(environmentId, target)); return }
                    is Verdict.Failed -> { fail(environmentId, from, target, verdict.message); return }
                    Verdict.Waiting -> Unit
                }
            } else if (current.environment != null && current.environment?.id != environmentId && current.connection == ConnectionStatus.Connected) {
                fail(environmentId, from, target, "Switched to another machine before the update finished. Reconnect to the updated machine to check its version.")
                return
            } else if (!connectedHere) {
                // Not connected, or still connecting: bring it back unless the user has to act first.
                val needsUser = nudgeReconnect(environmentId) == ReconnectNudge.NeedsUser
                _state.update { if (it.reconnectToFinish != needsUser) it.copy(reconnectToFinish = needsUser) else it }
            }
            if (connectedHere) _state.update { if (it.reconnectToFinish) it.copy(reconnectToFinish = false) else it }
            delay(nudgeIntervalMillis)
        }
        fail(environmentId, from, target, "T3 Code did not come back within 32 minutes. Reconnect to the machine and check its version.")
    }

    private sealed interface Verdict {
        data object Done : Verdict
        data object Waiting : Verdict
        data class Failed(val message: String) : Verdict
    }

    /** Upstream `runServerUpdate`: with an update id, only that update's outcome counts; without, the reported version does. */
    private fun verdict(ready: ServerLifecycleReady, target: String, updateId: String?): Verdict {
        if (updateId != null) {
            val outcome = ready.outcome?.takeIf { it.id == updateId } ?: return Verdict.Waiting
            return if (outcome.status == "committed") Verdict.Done else Verdict.Failed(outcome.reason ?: SERVER_UPDATE_LAUNCHER_MESSAGE)
        }
        return if (ready.serverVersion == target) Verdict.Done else Verdict.Waiting
    }

    /** The machine a check or update may run against: current, connected and with a live shell (not stale). */
    private fun liveEnvironmentId(): String? {
        val current = client.state.value
        return current.environment?.id?.takeIf { current.connection == ConnectionStatus.Connected && current.shellLive }
    }
}

internal fun ServerUpdateState.environmentIdOrNull(): String? = when (this) {
    ServerUpdateState.Idle -> null
    is ServerUpdateState.Checking -> environmentId
    is ServerUpdateState.Checked -> environmentId
    is ServerUpdateState.Running -> environmentId
    is ServerUpdateState.Failed -> environmentId
    is ServerUpdateState.Succeeded -> environmentId
}
