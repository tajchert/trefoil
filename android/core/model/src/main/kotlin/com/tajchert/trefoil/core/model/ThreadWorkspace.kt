package com.tajchert.trefoil.core.model

import kotlinx.serialization.Serializable

/* Workspace and linked-origin rules adapted from T3 Code `packages/contracts/src/orchestrationV2.ts` (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */

/** T3 `linkOrigin` without its session id: [access] is the link's pairing access (`full-access` or lower), [adopted] a user here took the thread over. */
@Serializable
data class ThreadLinkOrigin(val label: String = "", val access: String? = null, val adopted: Boolean = false)

/**
 * T3 `delegatedFrom`: the linked environment's thread that delegated this one. [claimId] is set when that thread is a
 * captain that took this one over: it was the user's own.
 */
@Serializable
data class ThreadDelegatedFrom(val environmentId: String, val threadId: String, val title: String = "", val claimId: String? = null)

/** T3 `ThreadWorkspaceDestination` for `threads.moveWorkspace`. */
sealed interface ThreadWorkspaceTarget {
    data class Project(val projectId: String) : ThreadWorkspaceTarget
    data object Scratch : ThreadWorkspaceTarget
    data class Directory(val path: String) : ThreadWorkspaceTarget
    data class ProjectDirectory(val path: String) : ThreadWorkspaceTarget
}

/** `threads.moveWorkspace` success: the thread's project and working directory after the move. */
data class ThreadWorkspaceMove(val projectId: String, val cwd: String)

/** The server definitely refused a workspace move; [message] is its reason, safe to show. */
class ThreadWorkspaceRefused(message: String) : IllegalStateException(message)

/**
 * The thread moved, but the server failed a follow-up step (T3: updating its scheduled tasks). [message] is the server's
 * explanation. Not a refusal: reconcile from the shell (which shows the new workspace) before offering a retry.
 */
class ThreadWorkspacePartiallyMoved(message: String) : IllegalStateException(message)

private const val MISSING_WORKSPACE_MESSAGE_PREFIX = "This thread's workspace folder no longer exists or is not a directory: "
private const val LEGACY_MISSING_WORKSPACE_MESSAGE_SUFFIX = ". Restore the folder at this path before retrying."

/** T3 `missingWorkspacePath`: the folder a missing-workspace error names, or null for any other message. */
fun missingWorkspacePath(message: String?): String? {
    if (message == null || !message.startsWith(MISSING_WORKSPACE_MESSAGE_PREFIX)) return null
    return message.removePrefix(MISSING_WORKSPACE_MESSAGE_PREFIX).removeSuffix(LEGACY_MISSING_WORKSPACE_MESSAGE_SUFFIX)
}

/** The thread's working directory: its worktree, else [project]'s root; null when neither is known. */
fun ThreadSummary.workspaceCwd(project: Project?): String? =
    worktreePath?.takeIf { it.isNotBlank() } ?: project?.path?.takeIf { it.isNotBlank() }

/**
 * The missing folder when [lastError][ThreadSummary.lastError] reports this thread's own cwd as gone (T3 mobile
 * `useThreadWorkspace`), else null. An error about another path (an earlier workspace) does not count.
 */
fun ThreadSummary.missingWorkspace(project: Project?): String? {
    val cwd = workspaceCwd(project) ?: return null
    return missingWorkspacePath(lastError)?.takeIf { it == cwd }
}

/** T3 `isMovedThreadId`: the thread arrived through a move from a linked environment. */
fun isMovedThreadId(threadId: String): Boolean = threadId.startsWith("thread:import:")

/**
 * A thread moved here over a link below full access that nobody here has adopted yet, so it stays fenced to that link
 * (T3 `isMovedThreadId` and `linkOriginIsFenced`). `threadHandoff.adopt` takes it over.
 */
val ThreadSummary.isAwaitingAdoption: Boolean
    get() = isMovedThreadId(id) && linkOrigin != null && linkOrigin.access != "full-access" && !linkOrigin.adopted
