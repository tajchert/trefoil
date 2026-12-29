/* Server update flow adapted from T3 Code `runServerUpdate` (packages/client-runtime/src/state/server.ts) and mobile
 * `SettingsEnvironmentDetailRouteScreen` (MIT). Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil

import com.tajchert.trefoil.core.model.ConnectionStatus
import com.tajchert.trefoil.core.model.ServerLifecycleReady
import com.tajchert.trefoil.core.model.ServerMaintenance
import com.tajchert.trefoil.core.model.ServerReleaseCheck
import com.tajchert.trefoil.core.model.ServerUpdateStage
import com.tajchert.trefoil.core.model.compareT3Versions
import com.tajchert.trefoil.core.model.crossesT3ReleaseTrack
import com.tajchert.trefoil.core.model.ServerUpdateState
import com.tajchert.trefoil.core.model.TrefoilClient
import com.tajchert.trefoil.core.model.UncertainOutcomeException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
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
    /** Another machine is selected: the update's machine is not brought back until the user switches to it. */
    OtherMachine,
}

/** The update card's state: [update] for the machine it names, and whether the user must reconnect to finish. */
data class ServerUpdateViewState(val update: ServerUpdateState = ServerUpdateState.Idle, val reconnectToFinish: Boolean = false, val otherMachine: Boolean = false)

internal const val SERVER_UPDATE_RESUME_LIMIT_MS = 32 * 60 * 1000L
internal const val SERVER_UPDATE_NUDGE_INTERVAL_MS = 1_000L
private const val BASELINE_TIMEOUT_MS = 3_000L
internal const val SERVER_UPDATE_AUTO_CHECK_INTERVAL_MS = 6 * 60 * 60 * 1000L
internal const val SERVER_UPDATE_LAUNCHER_MESSAGE = "The service launcher resumed without committing the requested server version."

/** When the automatic read-only release check last ran for a machine (wall-clock millis), kept per environment id. */
interface ServerUpdateAutoCheckStore {
    fun lastCheck(environmentId: String): Long?
    fun recordCheck(environmentId: String, at: Long)
    /** The newer release the last check found for a machine (null: none), so the dot survives a restart or a machine switch. */
    fun foundRelease(environmentId: String): ServerReleaseCheck?
    fun recordFoundRelease(environmentId: String, check: ServerReleaseCheck?)
}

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
    /** Null turns the automatic check off. */
    private val autoCheckStore: ServerUpdateAutoCheckStore? = null,
    private val wallClock: () -> Long = { System.currentTimeMillis() },
    private val autoCheckIntervalMillis: Long = SERVER_UPDATE_AUTO_CHECK_INTERVAL_MS,
) {
    private val _state = MutableStateFlow(ServerUpdateViewState())
    val state: StateFlow<ServerUpdateViewState> = _state.asStateFlow()
    private var lastMaintenance: ServerMaintenance? = null
    /**
     * Self-update capabilities of the connected server (null when not connected), kept from the last read while an update of
     * that machine is running or has just ended, so the card stays through the restart.
     */
    val maintenance: StateFlow<ServerMaintenance?> = combine(client.serverMaintenance, _state) { live, view ->
        if (live != null) { lastMaintenance = live; live }
        else lastMaintenance?.takeIf { kept ->
            val update = view.update
            (update is ServerUpdateState.Running || update is ServerUpdateState.Failed || update is ServerUpdateState.Succeeded) && update.environmentIdOrNull() == kept.environmentId
        }
    }.stateIn(scope, SharingStarted.Eagerly, client.serverMaintenance.value)
    private var checking: Job? = null
    private var autoChecking: Job? = null
    private var autoCheckingEnvironment: String? = null
    private var resuming: Job? = null
    /** The machine whose install request is in flight or being resumed; a second one never starts beside it. */
    private var updating: String? = null

    init {
        // Switching machines drops a result or check that is about another one; a running update keeps being followed.
        scope.launch {
            client.state.map { it.environment?.id }.distinctUntilChanged().collect { id ->
                if (id != null && autoCheckingEnvironment != id) autoChecking?.cancel()
                val shown = _state.value.update.environmentIdOrNull() ?: return@collect
                if (id != null && id != shown && _state.value.update !is ServerUpdateState.Running) reset()
            }
        }
        if (autoCheckStore != null) scope.launch {
            // Only when a machine's capabilities appear while it is connected, and the card is idle; the 6 h throttle covers the rest.
            combine(client.serverMaintenance, client.state.map { s -> s.environment?.id?.takeIf { s.connection == ConnectionStatus.Connected } }.distinctUntilChanged(),
                _state.map { it.update == ServerUpdateState.Idle }.distinctUntilChanged()) { live, connected, idle ->
                live?.takeIf { it.environmentId == connected && idle && it.updatesManagedBy == null }
            }.distinctUntilChanged().collect { found -> if (found != null) autoCheck(found, autoCheckStore) }
        }
    }

    /**
     * A silent, read-only look for a newer release: only a result with a target is shown; a failure or "up to date" leaves the card as it was.
     * A release found earlier and still newer than the server is shown again without a request. The 6 h window starts only from a reply that was used.
     */
    private fun autoCheck(maintenance: ServerMaintenance, store: ServerUpdateAutoCheckStore) {
        val environmentId = maintenance.environmentId
        if (updating != null || (autoCheckingEnvironment == environmentId && autoChecking?.isActive == true) || _state.value.update != ServerUpdateState.Idle) return
        val kept = store.foundRelease(environmentId)
        val keptTarget = kept?.targetVersion
        if (kept != null && keptTarget != null) {
            if (!crossesT3ReleaseTrack(maintenance.serverVersion, keptTarget) && compareT3Versions(keptTarget, maintenance.serverVersion) > 0) {
                _state.update { if (it.update == ServerUpdateState.Idle) ServerUpdateViewState(ServerUpdateState.Checked(environmentId, kept.copy(fromVersion = maintenance.serverVersion))) else it }
                return
            }
            store.recordFoundRelease(environmentId, null)
        }
        val at = wallClock()
        val last = store.lastCheck(environmentId)
        if (last != null && at - last in 0 until autoCheckIntervalMillis) return
        autoCheckingEnvironment = environmentId
        autoChecking = scope.launch {
            val check = try { client.checkServerRelease(environmentId) } catch (error: CancellationException) { throw error } catch (_: Exception) { return@launch }
            if (check.targetVersion == null) { store.recordCheck(environmentId, at); store.recordFoundRelease(environmentId, null); return@launch }
            var shown = false
            _state.update {
                if (it.update == ServerUpdateState.Idle && updating == null && client.state.value.environment?.id == environmentId) { shown = true; ServerUpdateViewState(ServerUpdateState.Checked(environmentId, check)) } else it
            }
            if (shown) { store.recordCheck(environmentId, at); store.recordFoundRelease(environmentId, check) }
        }
    }

    /** Read-only lookup of the newest release. Never starts an update. */
    fun check() {
        val environmentId = liveEnvironmentId() ?: return
        if (updating != null || _state.value.update is ServerUpdateState.Checking) return
        autoChecking?.cancel()
        _state.value = ServerUpdateViewState(ServerUpdateState.Checking(environmentId))
        checking = scope.launch {
            val result = try { ServerUpdateState.Checked(environmentId, client.checkServerRelease(environmentId).also { autoCheckStore?.recordFoundRelease(environmentId, it.takeIf { c -> c.targetVersion != null }) }) }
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
        // Refused since it was offered: say why rather than ignore the tap.
        maintenance.refusedUpdates[target]?.let { fail(environmentId, from, target, it); return }
        updating = environmentId
        _state.value = ServerUpdateViewState(ServerUpdateState.Running(environmentId, ServerUpdateStage.Downloading, from, target))
        resuming = scope.launch {
            // What the server last announced, to tell its restart from a replay of that. A failed read only makes the first replay the baseline.
            val baseline = try { client.serverLifecycleReady(environmentId, BASELINE_TIMEOUT_MS).at } catch (error: CancellationException) { throw error } catch (_: Exception) { null }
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
            resume(environmentId, from, target, accepted.updateId, baseline)
        }
    }

    /**
     * Clears a finished result (success, failure, an old check), or stops waiting for a restart: it only stops observing,
     * sends nothing, and a check is possible afterwards. An update that is still being sent stays.
     */
    fun dismiss() {
        val running = _state.value.update as? ServerUpdateState.Running
        if (running != null) {
            if (running.stage != ServerUpdateStage.Resuming) return
            resuming?.cancel(); updating = null
        }
        reset()
    }

    private fun reset() { checking?.cancel(); autoChecking?.cancel(); _state.value = ServerUpdateViewState() }

    private fun showStage(environmentId: String, stage: ServerUpdateStage) = _state.update {
        val running = it.update as? ServerUpdateState.Running
        if (running != null && running.environmentId == environmentId && running.stage != ServerUpdateStage.Resuming) it.copy(update = running.copy(stage = stage)) else it
    }

    private fun fail(environmentId: String, from: String, target: String?, message: String) {
        updating = null
        _state.value = ServerUpdateViewState(ServerUpdateState.Failed(environmentId, from, target, message))
    }

    private suspend fun resume(environmentId: String, from: String, target: String, updateId: String?, firstBaseline: String?) {
        var baseline = firstBaseline
        val started = now()
        while (now() - started < resumeLimitMillis) {
            val current = client.state.value
            val connectedHere = current.connection == ConnectionStatus.Connected && current.environment?.id == environmentId
            if (connectedHere && current.shellLive) {
                val ready = try { client.serverLifecycleReady(environmentId) } catch (error: CancellationException) { throw error } catch (_: Exception) { null }
                if (ready != null && baseline == null && (ready.outcome == null || ready.outcome?.id != updateId) && ready.serverVersion != target) baseline = ready.at // the old server's replay
                else if (ready != null) when (val verdict = verdict(ready, target, updateId, baseline)) {
                    is Verdict.Done -> { updating = null; _state.value = ServerUpdateViewState(ServerUpdateState.Succeeded(environmentId, target)); return }
                    is Verdict.Failed -> { fail(environmentId, from, target, verdict.message); return }
                    Verdict.Waiting -> Unit
                }
            } else if (current.environment != null && current.environment?.id != environmentId && current.connection == ConnectionStatus.Connected) {
                fail(environmentId, from, target, "Switched to another machine before the update finished. Reconnect to the updated machine to check its version.")
                return
            } else if (!connectedHere) {
                // Not connected, or still connecting: bring it back unless the user has to act first.
                val nudge = nudgeReconnect(environmentId)
                val needsUser = nudge == ReconnectNudge.NeedsUser
                val other = nudge == ReconnectNudge.OtherMachine
                _state.update { if (it.reconnectToFinish != needsUser || it.otherMachine != other) it.copy(reconnectToFinish = needsUser, otherMachine = other) else it }
            }
            if (connectedHere) _state.update { if (it.reconnectToFinish || it.otherMachine) it.copy(reconnectToFinish = false, otherMachine = false) else it }
            delay(nudgeIntervalMillis)
        }
        fail(environmentId, from, target, "T3 Code did not come back within 32 minutes. Reconnect to the machine and check its version.")
    }

    private sealed interface Verdict {
        data object Done : Verdict
        data object Waiting : Verdict
        data class Failed(val message: String) : Verdict
    }

    /**
     * Upstream `matchesServerUpdateResumeEvent` / `validateServerUpdateReadyEvent`. A ready with the baseline's `at` is the
     * old server's replay. With an update id only its outcome counts: committed for the target version (and the server on it)
     * is done, a non-committed one fails with its reason, a new ready without it fails. Without an id a new ready decides by version.
     */
    private fun verdict(ready: ServerLifecycleReady, target: String, updateId: String?, baseline: String?): Verdict {
        if (ready.at == baseline) return Verdict.Waiting
        if (updateId != null) {
            val outcome = ready.outcome?.takeIf { it.id == updateId } ?: return Verdict.Failed(SERVER_UPDATE_LAUNCHER_MESSAGE)
            if (outcome.status != "committed") return Verdict.Failed(outcome.reason ?: SERVER_UPDATE_LAUNCHER_MESSAGE)
            return if (outcome.targetVersion == target && ready.serverVersion == target) Verdict.Done else Verdict.Failed(SERVER_UPDATE_LAUNCHER_MESSAGE)
        }
        return if (ready.serverVersion == target) Verdict.Done else Verdict.Failed(SERVER_UPDATE_LAUNCHER_MESSAGE)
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
