package com.tajchert.trefoil.core.model

/* Add-project rules adapted from T3 Code `packages/client-runtime/src/operations/projects.ts`,
 * `packages/shared/src/{path.ts,cloneUrl.ts}` and `packages/contracts/src/projectClone.ts` (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */

/** What the connected server offers for adding a project; see [ClientState.addProjectConfig]. */
data class AddProjectConfig(
    /** `ServerConfig.newProjectsRoot`; null hides "New project". */
    val newProjectsRoot: String?,
    /** `settings.addProjectBaseDirectory` ("" = home). */
    val baseDirectory: String,
    /** `settings.ghqCloneLayout`: clones go to `<base>/<host>/<owner>/<repo>`. */
    val ghqCloneLayout: Boolean,
    /** `settings.offeredSourceControlProviders`; an unset kind is off, except GitHub. */
    val offeredProviders: Map<String, Boolean>,
    /** The host runs Windows (`ServerConfig.platform` / `os`); only then do `C:\` paths resolve. */
    val windowsHost: Boolean,
    /** `environment.capabilities.projectCloneTracking`; false hides every clone row. */
    val cloneSupported: Boolean,
)

enum class ProviderAuth { Authenticated, Unauthenticated, Unknown }

/** One `server.discoverSourceControl` provider, with its add-project readiness ([AddProjectRules.readiness]). */
data class SourceControlProvider(
    val kind: String, val label: String, val available: Boolean, val auth: ProviderAuth,
    val account: String?, val host: String?, val installHint: String?, val detail: String?,
    /** Repository field hint: "owner/repo" (GitHub), "group/project" (GitLab), else "repository". */
    val hint: String,
    val ready: Boolean, val readinessMessage: String?,
)

/** T3 `SourceControlRepositoryInfo`. */
data class RepositoryInfo(val provider: String, val nameWithOwner: String, val url: String, val sshUrl: String)
data class BrowseEntry(val name: String, val fullPath: String)
/** `filesystem.browse` directories under [parentPath]. [pathMissing]: the folder does not exist (a clone creates it). */
data class BrowseResult(val parentPath: String, val entries: List<BrowseEntry>, val pathMissing: Boolean = false)

enum class ClonePhase { Running, Done, Failed, Cancelled }
enum class CloneStage { Connecting, Counting, Receiving, Resolving, Checkout }

/** T3 `ProjectCloneSnapshot` of one tracked clone. */
data class ProjectCloneProgress(
    val projectId: String, val remoteUrl: String, val destinationPath: String, val repository: RepositoryInfo?,
    val phase: ClonePhase, val stage: CloneStage, val percent: Int?, val detail: String?, val stalled: Boolean,
    val error: String?, val sequence: Long,
)

/** A project the server created. [commitError]: `projects.createNew` made it without a first commit (non-blocking). */
data class CreatedProject(val projectId: String, val workspaceRoot: String, val commitError: String? = null)

/** Refusals are definite: nothing changed on the server. [message] is the server's reason, safe to show. */
class ProjectCreationRefused(message: String) : IllegalStateException(message)

/** Pure add-project rules (T3 mobile `AddProjectScreen` and client-runtime `operations/projects.ts`). */
object AddProjectRules {
    fun readiness(kind: String, label: String, discovered: SourceControlProvider?): Pair<Boolean, String?> = TODO()
    fun visibleProviders(all: List<SourceControlProvider>, offered: Map<String, Boolean>): List<SourceControlProvider> = TODO()
    fun normalizePastedCloneUrl(input: String): String = TODO()
    fun repositoryInputError(provider: String, input: String): String? = TODO()
    fun cloneDirectoryName(remoteUrl: String): String = TODO()
    fun initialBase(baseDirectory: String): String = TODO()
    fun defaultCloneDestination(base: String, remoteUrl: String, ghq: Boolean): String = TODO()
    fun defaultCloneUrl(info: RepositoryInfo): String = TODO()
    fun resolvePathError(input: String, windowsHost: Boolean): String? = TODO()
    fun titleFromPath(path: String): String = TODO()
    fun newProjectPathPreview(root: String, name: String): String = TODO()
    fun cloneSummary(p: ProjectCloneProgress): String = TODO()
}
