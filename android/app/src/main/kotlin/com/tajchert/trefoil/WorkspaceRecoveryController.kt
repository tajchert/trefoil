/* Missing-workspace recovery adapted from T3 Code mobile `useThreadWorkspace` (`useMissingWorkspace`) (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil

import com.tajchert.trefoil.core.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** The last `filesystem.getMetadata` check of a missing workspace folder. */
enum class WorkspaceCheck {
    /** Not checked yet (no live connection so far). */
    Unchecked,
    Checking,
    /** The check ran and the folder is still gone. */
    Missing,
    /** The check could not run (no filesystem read, dropped connection, malformed reply): never blocks sending. */
    Failed,
}

/**
 * The selected thread's working directory [path] is gone: the server's `lastError` names it (T3 `missingWorkspacePath`) and no
 * check since has found it. [canChangeProject] mirrors T3: neither a thread on its own worktree, a side chat, nor one in the scratch project
 * can change project from here. Pass the displayed value back to [WorkspaceRecoveryController.checkAgain].
 */
data class WorkspaceMissing(
    val environmentId: String,
    val threadId: String,
    val path: String,
    val canChangeProject: Boolean,
    val check: WorkspaceCheck,
    /** The failure occurrence this state belongs to (latest run, else the thread). */
    internal val failure: String = threadId,
) {
    val checking: Boolean get() = check == WorkspaceCheck.Checking
    /** Whether the composer should hold sends; a failed check never does (T3: "must not block sending"). */
    val blocksSending: Boolean get() = check != WorkspaceCheck.Failed
    internal val key: WorkspaceFailureKey get() = WorkspaceFailureKey(environmentId, threadId, path, failure)
}

/** One failure of one folder: a new run failing on the same path is a new key, so it is checked again. */
internal data class WorkspaceFailureKey(val environmentId: String, val threadId: String, val path: String, val failure: String)

/** A thread's missing folder before any check, plus whether it may change project. */
internal data class WorkspaceCandidate(val key: WorkspaceFailureKey, val canChangeProject: Boolean)

/** The [threadId] thread's missing folder in [state]; null when its cwd is not reported gone. */
internal fun missingWorkspaceCandidate(state: ClientState, threadId: String? = state.selectedThreadId): WorkspaceCandidate? {
    val environmentId = state.environment?.id ?: return null
    val thread = state.threads.firstOrNull { it.id == threadId } ?: return null
    val project = state.projects.firstOrNull { it.id == thread.projectId }
    val path = thread.missingWorkspace(project) ?: return null
    return WorkspaceCandidate(WorkspaceFailureKey(environmentId, thread.id, path, thread.latestRunId ?: thread.id),
        canChangeProject = thread.worktreePath == null && project?.isScratch != true && !thread.sideChat)
}

/**
 * Per-thread missing-workspace state for the thread screen and composer (memory only). When the selected thread's cwd is reported
 * gone it checks the folder once per failure ([TrefoilClient.checkWorkspacePath], a read); [checkAgain] repeats it. The state clears
 * only when a check finds the folder, or when the server's error no longer names the cwd. Checks never send a mutation.
 *
 * Everything derives from one [ClientState] snapshot at a time. Results are kept per failure occurrence and dropped as soon as the
 * shell clears or replaces that failure, so the map stays bounded and a later identical failure is checked afresh; a check that
 * completes after its result was dropped is ignored.
 */
class WorkspaceRecoveryController(
    private val scope: CoroutineScope,
    private val client: TrefoilClient,
) {
    private val lock = Any()
    /** Check outcomes by failure; guarded by [lock]. */
    private val results = HashMap<WorkspaceFailureKey, Result>()
    private var tokens = 0L
    private val published = MutableStateFlow<WorkspaceMissing?>(null)

    /** The selected thread's missing workspace, or null when there is none (or a check found the folder). */
    val state: StateFlow<WorkspaceMissing?> = published.asStateFlow()

    init {
        scope.launch { client.state.collect(::onSnapshot) }
    }

    /**
     * "Check again" for the [displayed] missing folder. Ignored unless it is still the selected thread's current failure in the
     * latest snapshot, the connection is live, and no check of it runs.
     */
    fun checkAgain(displayed: WorkspaceMissing) {
        val snapshot = client.state.value
        val start = synchronized(lock) {
            val candidate = missingWorkspaceCandidate(snapshot) ?: return
            if (candidate.key != displayed.key || snapshot.connection != ConnectionStatus.Connected) return
            if (results[candidate.key]?.outcome == Outcome.Checking) return
            begin(candidate.key).also { publish(snapshot) }
        }
        run(start)
    }

    private fun onSnapshot(snapshot: ClientState) {
        val start = synchronized(lock) {
            prune(snapshot)
            val candidate = missingWorkspaceCandidate(snapshot)
            val begin = if (candidate != null && snapshot.connection == ConnectionStatus.Connected && candidate.key !in results) begin(candidate.key) else null
            publish(snapshot)
            begin
        }
        start?.let(::run)
    }

    /** Keeps only results whose failure is still reported for that thread in this snapshot. Caller holds [lock]. */
    private fun prune(snapshot: ClientState) {
        if (results.isEmpty()) return
        results.keys.removeAll { key -> missingWorkspaceCandidate(snapshot, key.threadId)?.key != key }
    }

    /** Caller holds [lock]. */
    private fun publish(snapshot: ClientState) {
        val candidate = missingWorkspaceCandidate(snapshot)
        val result = candidate?.let { results[it.key] }
        published.value = if (candidate == null || result?.outcome == Outcome.Found) null else candidate.key.let { key ->
            WorkspaceMissing(key.environmentId, key.threadId, key.path, candidate.canChangeProject, result?.outcome?.check ?: WorkspaceCheck.Unchecked, key.failure)
        }
    }

    private class Start(val key: WorkspaceFailureKey, val token: Long)

    /** Caller holds [lock]. */
    private fun begin(key: WorkspaceFailureKey): Start {
        val token = ++tokens
        results[key] = Result(Outcome.Checking, token)
        return Start(key, token)
    }

    private fun run(start: Start) {
        scope.launch {
            val outcome = try {
                if (client.checkWorkspacePath(start.key.environmentId, start.key.path)) Outcome.Found else Outcome.Missing
            } catch (cancelled: CancellationException) {
                synchronized(lock) { if (results[start.key]?.token == start.token) results.remove(start.key) }
                throw cancelled
            } catch (_: Exception) {
                Outcome.Failed
            }
            synchronized(lock) {
                // Late completion of a dropped or superseded check: the failure it answered is gone.
                if (results[start.key]?.token != start.token) return@launch
                results[start.key] = Result(outcome, start.token)
                publish(client.state.value)
            }
        }
    }

    private data class Result(val outcome: Outcome, val token: Long)

    private enum class Outcome(val check: WorkspaceCheck?) {
        Checking(WorkspaceCheck.Checking), Missing(WorkspaceCheck.Missing), Failed(WorkspaceCheck.Failed), Found(null)
    }
}
