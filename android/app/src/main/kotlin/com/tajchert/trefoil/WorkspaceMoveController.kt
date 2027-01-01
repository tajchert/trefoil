/* Thread workspace moves adapted from T3 Code mobile `ThreadWorkspaceSheet` and `useCanMoveThreadWorkspace` (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil

import com.tajchert.trefoil.core.model.*
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What the sheet offers: pick a project (or scratch), or confirm continuing without a project (scratch only). */
enum class WorkspaceMoveMode { Project, Scratch }

/**
 * "Change project" open for [threadId] of [environmentId]; [id] is unique per opened sheet, so a submit, dismiss or result
 * never lands on a sheet opened later. [error] is the last failure; when [settled] the move may have happened (partial move,
 * unknown outcome), so the sheet offers no retry and the shell is left to reconcile.
 */
data class WorkspaceMoveSheet(
    val id: String,
    val environmentId: String,
    val threadId: String,
    val mode: WorkspaceMoveMode,
    val error: String? = null,
    val settled: Boolean = false,
)

/** Where a thread lives in the shell: its project and its own worktree, if any. */
data class WorkspacePlacement(val projectId: String, val worktreePath: String?)

internal val ThreadSummary.workspacePlacement: WorkspacePlacement get() = WorkspacePlacement(projectId, worktreePath)

/** A move that may have happened, held until the shell shows the thread elsewhere than [before] or a fresh snapshot arrives. */
data class WorkspaceMoveReconcile(val environmentId: String, val threadId: String, val before: WorkspacePlacement?)

/** Key of a thread's move state: thread ids are only unique within an environment. */
internal fun workspaceMoveKey(environmentId: String?, threadId: String?): String = "$environmentId\u0000$threadId"

/**
 * [busy] holds the [keys][workspaceMoveKey] whose `threads.moveWorkspace` is in flight, [reconciling] the ones whose last move
 * may have happened and is not yet visible in the shell. Either way that thread takes no second move.
 */
data class WorkspaceMoveState(
    val sheet: WorkspaceMoveSheet? = null,
    val busy: Set<String> = emptySet(),
    val reconciling: Map<String, WorkspaceMoveReconcile> = emptyMap(),
) {
    fun blocks(environmentId: String?, threadId: String?): Boolean = workspaceMoveKey(environmentId, threadId).let { it in busy || it in reconciling }

    /** Whether the selected thread of [client] can change project now: [canMoveThreadWorkspace] and no move pending for it. */
    fun allows(client: ClientState): Boolean =
        canMoveThreadWorkspace(client) && !blocks(client.environment?.id, client.selectedThreadId)
}

/**
 * T3 eligibility for a move: not deleted or archived, not a subagent, and no thread handoff waiting or under way. A side chat
 * stays with its project, except that one whose folder is gone ([folderMissing]) may continue in scratch.
 */
internal fun ThreadSummary.workspaceMoveEligible(handoff: ThreadHandoff?, folderMissing: Boolean = false): Boolean =
    deletedAt == null && !archived && archivedAt == null && relationshipToParent != "subagent" && (!sideChat || folderMissing) && handoff.canStartHandoff

/**
 * Whether [threadId] can change project now: the server supports `threads.moveWorkspace`, thread writes are allowed on a live,
 * synchronized shell (not a stale cache), and the thread is [eligible][workspaceMoveEligible].
 */
internal fun canMoveThreadWorkspace(state: ClientState, threadId: String? = state.selectedThreadId): Boolean {
    if (!state.threadWorkspaceMovesSupported || state.connection != ConnectionStatus.Connected || !state.canWriteThreads || !state.shellLive) return false
    val thread = state.threads.firstOrNull { it.id == threadId } ?: return false
    val handoff = if (thread.id == state.selectedThreadId) state.selectedHandoff else thread.handoff
    return thread.workspaceMoveEligible(handoff, thread.missingWorkspace(state.projects.firstOrNull { it.id == thread.projectId }) != null)
}

/** Whether [threadId] may move to another project, not only to scratch: never a side chat. */
private fun canChangeThreadProject(state: ClientState, threadId: String): Boolean = state.threads.none { it.id == threadId && it.sideChat }

internal const val WORKSPACE_MOVE_UNKNOWN = "The project change may or may not have happened. Check the thread's project before trying again."
internal const val WORKSPACE_MOVE_FAILED = "Could not change the project."
internal const val WORKSPACE_MOVE_UNAVAILABLE = "Changing the project is unavailable right now. Reconnect and try again."

/** A partial move (T3 `ThreadWorkspacePartiallyMoved`): the thread moved, but a follow-up step failed. */
internal fun workspacePartialMoveMessage(reason: String?): String {
    val detail = reason?.trim()?.trimEnd('.')?.takeIf { it.isNotEmpty() }
    return "The thread moved, but not every step finished${detail?.let { " ($it)" } ?: ""}. Check its project before changing it again."
}

/**
 * Changes the selected thread's workspace (T3 `threads.moveWorkspace`, `project` and `scratch` targets only). Each move is sent
 * once through [track] (counted as a mutation in flight) and never replayed: a refusal shows the server's reason and may be retried;
 * a partial move or an unknown outcome is final in the sheet and holds further moves of that thread until the shell reconciles
 * (the thread shows up elsewhere, or a fresh shell snapshot arrives, which a read-only [TrefoilClient.refreshThreads] asks for).
 * Results that arrive after their sheet closed go to [notify].
 */
class WorkspaceMoveController(
    private val scope: CoroutineScope,
    private val client: TrefoilClient,
    private val track: suspend (suspend () -> Unit) -> Unit = { it() },
    private val notify: (String) -> Unit = {},
    private val newSheetId: () -> String = { UUID.randomUUID().toString() },
) {
    private val _state = MutableStateFlow(WorkspaceMoveState())
    val state: StateFlow<WorkspaceMoveState> = _state.asStateFlow()

    init {
        scope.launch {
            var previous: ClientState? = null
            client.state.collect { current ->
                val environmentId = current.environment?.id
                // A shell that becomes live again for the same environment is a fresh, synchronized snapshot.
                val freshSnapshot = previous?.let { it.environment?.id == environmentId && !it.shellLive } == true && current.shellLive
                previous = current
                _state.update { s ->
                    // Another machine or a dropped connection: the open sheet's choices no longer apply. Moves in flight keep their key.
                    val sheet = s.sheet?.takeIf { current.connection == ConnectionStatus.Connected && it.environmentId == environmentId }
                    val reconciling = if (!current.shellLive) s.reconciling else s.reconciling.filterValues { pending ->
                        pending.environmentId != environmentId || (!freshSnapshot && current.placementOf(pending.threadId) == pending.before)
                    }
                    if (sheet == s.sheet && reconciling.size == s.reconciling.size) s else s.copy(sheet = sheet, reconciling = reconciling)
                }
            }
        }
    }

    /** "Change project…" ([WorkspaceMoveMode.Project]) or "Continue without project" ([WorkspaceMoveMode.Scratch]) for the selected thread. */
    fun openSheet(mode: WorkspaceMoveMode) {
        val current = client.state.value
        val environmentId = current.environment?.id ?: return
        val threadId = current.selectedThreadId ?: return
        if (!canMoveThreadWorkspace(current, threadId)) return
        if (mode == WorkspaceMoveMode.Project && !canChangeThreadProject(current, threadId)) return
        _state.update { if (it.blocks(environmentId, threadId)) it else it.copy(sheet = WorkspaceMoveSheet(newSheetId(), environmentId, threadId, mode)) }
    }

    /** Closes the sheet [sheetId]; a later sheet stays open. */
    fun closeSheet(sheetId: String) = _state.update { if (it.sheet?.id == sheetId) it.copy(sheet = null) else it }

    /** Sends one move to [target] from the open sheet [sheetId]; revalidated against the latest snapshot first. */
    fun move(sheetId: String, target: ThreadWorkspaceTarget) {
        require(target is ThreadWorkspaceTarget.Project || target == ThreadWorkspaceTarget.Scratch) { "Only project and scratch moves" }
        val before = _state.value
        val sheet = before.sheet?.takeIf { it.id == sheetId && !it.settled } ?: return
        val environmentId = sheet.environmentId
        val threadId = sheet.threadId
        if (before.blocks(environmentId, threadId)) return
        val snapshot = client.state.value
        val refusal = when {
            snapshot.environment?.id != environmentId || snapshot.selectedThreadId != threadId || !canMoveThreadWorkspace(snapshot, threadId) ||
                (target is ThreadWorkspaceTarget.Project && !canChangeThreadProject(snapshot, threadId)) -> WORKSPACE_MOVE_UNAVAILABLE
            target is ThreadWorkspaceTarget.Project && snapshot.projects.none { it.id == target.projectId && !it.isScratch } -> "That project is no longer available."
            else -> null
        }
        if (refusal != null) { _state.update { s -> s.sheet?.takeIf { it.id == sheetId }?.let { s.copy(sheet = it.copy(error = refusal)) } ?: s }; return }
        val key = workspaceMoveKey(environmentId, threadId)
        val placement = snapshot.placementOf(threadId)
        if (!_state.compareAndSet(before, before.copy(busy = before.busy + key, sheet = sheet.copy(error = null)))) return
        // Set just before the command goes out: a move cancelled after that may have happened, so it waits for the shell too.
        val dispatched = AtomicBoolean(false)
        val pending = WorkspaceMoveReconcile(environmentId, threadId, placement)
        val job = scope.launch {
            val failure: Pair<String, Boolean>? = try { track { dispatched.set(true); client.moveThreadWorkspace(environmentId, threadId, target) }; null }
            catch (e: CancellationException) { throw e }
            catch (e: ThreadWorkspaceRefused) { (e.message ?: WORKSPACE_MOVE_FAILED) to false }
            catch (e: ThreadWorkspacePartiallyMoved) { workspacePartialMoveMessage(e.message) to true }
            catch (_: UncertainOutcomeException) { WORKSPACE_MOVE_UNKNOWN to true }
            // Anything else failed before the command was sent (not connected, not writable): safe to try again.
            catch (_: Exception) { WORKSPACE_MOVE_FAILED to false }
            val reconcile = failure?.second == true && client.state.value.let { it.environment?.id != environmentId || !it.shellLive || it.placementOf(threadId) == placement }
            var shown = false
            _state.update { s ->
                val open = s.sheet?.takeIf { it.id == sheetId }
                shown = open != null && failure != null
                s.copy(
                    busy = s.busy - key,
                    reconciling = if (reconcile) s.reconciling + (key to pending) else s.reconciling,
                    sheet = when { open == null -> s.sheet; failure == null -> null; else -> open.copy(error = failure.first, settled = failure.second) },
                )
            }
            if (failure != null && !shown) notify(failure.first)
            if (reconcile) confirmFromSnapshot(key, pending)
        }
        // Cancelled (even before it started): release the key; a command that may have gone out still waits for the shell.
        job.invokeOnCompletion { cause ->
            if (cause == null) return@invokeOnCompletion
            _state.update { s ->
                s.copy(busy = s.busy - key, reconciling = if (dispatched.get() && key !in s.reconciling) s.reconciling + (key to pending) else s.reconciling)
            }
        }
    }

    /** Asks for a fresh shell snapshot (read-only); once it is in, the thread's placement is authoritative and moves are offered again. */
    private fun confirmFromSnapshot(key: String, pending: WorkspaceMoveReconcile) = scope.launch {
        val refreshed = try { client.refreshThreads(); true } catch (e: CancellationException) { throw e } catch (_: Exception) { false }
        if (refreshed && client.state.value.environment?.id == pending.environmentId) {
            _state.update { s -> if (s.reconciling[key] == pending) s.copy(reconciling = s.reconciling - key) else s }
        }
    }
}

private fun ClientState.placementOf(threadId: String): WorkspacePlacement? = threads.firstOrNull { it.id == threadId }?.workspacePlacement
