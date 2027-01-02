package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.AddProjectConfig
import com.tajchert.trefoil.core.model.AddProjectRules
import com.tajchert.trefoil.core.model.BrowseEntry
import com.tajchert.trefoil.core.model.BrowseResult
import com.tajchert.trefoil.core.model.ClonePhase
import com.tajchert.trefoil.core.model.CloneStage
import com.tajchert.trefoil.core.model.CreatedProject
import com.tajchert.trefoil.core.model.ProjectCloneProgress
import com.tajchert.trefoil.core.model.ProviderAuth
import com.tajchert.trefoil.core.model.RepositoryInfo
import com.tajchert.trefoil.core.model.SourceControlProvider
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/* Wire shapes from T3 Code `packages/contracts` (`projectClone.ts`, `sourceControl.ts`, `filesystem.ts`, `orchestrationV2.ts`,
 * `server.ts`, `settings.ts`) and `packages/client-runtime/src/operations/commands.ts` (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */

internal const val PROJECTS_MUTATE_TAG = "projects.mutate"
internal const val PROJECTS_CREATE_NEW_TAG = "projects.createNew"
internal const val PROJECTS_ENSURE_SCRATCH_TAG = "projects.ensureScratch"
internal const val PROJECT_CLONE_START_TAG = "projectClone.start"
internal const val PROJECT_CLONE_CANCEL_TAG = "projectClone.cancel"
internal const val PROJECT_CLONE_RETRY_TAG = "projectClone.retry"
internal const val PROJECT_CLONES_STREAM_TAG = "subscribeProjectClones"
internal const val FILESYSTEM_BROWSE_TAG = "filesystem.browse"
internal const val DISCOVER_SOURCE_CONTROL_TAG = "server.discoverSourceControl"
internal const val LOOKUP_REPOSITORY_TAG = "sourceControl.lookupRepository"

/** Typed failures of the add-project writes: each is a definite refusal that changed nothing. */
internal val PROJECT_CREATION_ERROR_TAGS = setOf(
    "ProjectMutationError", "OrchestrationDispatchCommandError", "SourceControlRepositoryError", "EnvironmentAuthorizationError",
    // Named in the brief; not in the pinned contracts, harmless if a later server sends it.
    "ProjectConflictError",
)

private fun JsonObject.wireText(key: String): String? = get(key).optionText()
private fun JsonObject.untrimmedText(key: String): String? =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
private fun JsonObject.wireTrue(key: String): Boolean = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true

/**
 * An Effect `Schema.Option` field: `{"_tag":"Some","value":x}` or `{"_tag":"None"}` (effect 4 `Schema.toCodecJson`, no
 * `_id`). Lenient: a plain string reads as itself; absent, `null`, `None` and blank text read as null.
 */
internal fun JsonElement?.optionText(): String? = when (this) {
    is JsonObject -> if ((get("_tag") as? JsonPrimitive)?.content == "Some") get("value").optionText() else null
    is JsonPrimitive -> takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
    else -> null
}

/** [ClientState.addProjectConfig] from a `ServerConfig` and (when newer) its `settings`. */
internal fun addProjectConfig(config: JsonObject, settings: JsonObject? = config["settings"] as? JsonObject): AddProjectConfig {
    val environment = config["environment"] as? JsonObject
    val os = ((environment?.get("platform") as? JsonObject)?.wireText("os") ?: (config["platform"] as? JsonObject)?.wireText("os"))?.lowercase()
    val offered = (settings?.get("offeredSourceControlProviders") as? JsonObject)?.mapNotNull { (kind, value) ->
        (value as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull?.let { kind to it }
    }?.toMap().orEmpty()
    return AddProjectConfig(
        newProjectsRoot = config.wireText("newProjectsRoot"),
        baseDirectory = settings?.wireText("addProjectBaseDirectory").orEmpty(),
        ghqCloneLayout = settings?.wireTrue("ghqCloneLayout") == true,
        offeredProviders = offered,
        windowsHost = os == "windows" || os == "win32",
        cloneSupported = (environment?.get("capabilities") as? JsonObject)?.wireTrue("projectCloneTracking") == true,
        scratchSupported = scratchWorkspaceRoot(config) != null,
        newProjectDestination = config.wireText("newProjectDestination"),
    )
}

/** `server.discoverSourceControl` `sourceControlProviders`, each with its add-project readiness and hint. */
internal fun sourceControlProviders(reply: JsonElement): List<SourceControlProvider> =
    ((reply as? JsonObject)?.get("sourceControlProviders") as? JsonArray).orEmpty().mapNotNull { element ->
        val row = element as? JsonObject ?: return@mapNotNull null
        val kind = row.wireText("kind") ?: return@mapNotNull null
        val label = row.wireText("label") ?: kind
        val auth = row["auth"] as? JsonObject
        val parsed = SourceControlProvider(
            kind = kind, label = label, available = row.wireText("status") == "available",
            auth = when (auth?.wireText("status")) { "authenticated" -> ProviderAuth.Authenticated; "unauthenticated" -> ProviderAuth.Unauthenticated; else -> ProviderAuth.Unknown },
            account = auth?.get("account").optionText(), host = auth?.get("host").optionText(),
            installHint = row.wireText("installHint"),
            detail = auth?.get("detail").optionText() ?: row["detail"].optionText(),
            hint = AddProjectRules.repositoryHint(kind), ready = false, readinessMessage = null,
        )
        val (ready, message) = AddProjectRules.readiness(kind, label, parsed)
        parsed.copy(ready = ready, readinessMessage = message)
    }

/** T3 `SourceControlRepositoryInfo`; null when a field is missing. */
internal fun repositoryInfo(value: JsonElement?): RepositoryInfo? {
    val row = value as? JsonObject ?: return null
    return RepositoryInfo(row.wireText("provider") ?: return null, row.wireText("nameWithOwner") ?: return null,
        row.wireText("url") ?: return null, row.wireText("sshUrl") ?: return null)
}

internal fun browsePayload(partialPath: String): JsonObject = buildJsonObject { put("partialPath", partialPath) }

/** `filesystem.browse` reply: directories only (the server lists nothing else). */
internal fun browseResult(reply: JsonElement, partialPath: String): BrowseResult {
    val row = reply as? JsonObject ?: error("Invalid folder listing")
    val entries = (row["entries"] as? JsonArray).orEmpty().mapNotNull { element ->
        val entry = element as? JsonObject ?: return@mapNotNull null
        // Untrimmed: `demo ` and `demo` are different folders.
        BrowseEntry(entry.untrimmedText("name") ?: return@mapNotNull null, entry.untrimmedText("fullPath") ?: return@mapNotNull null)
    }
    return BrowseResult(row.wireText("parentPath") ?: partialPath, entries)
}

/** A `FilesystemBrowseError` saying the folder does not exist (`pathMissing`), as an empty listing; else null. */
internal fun missingBrowseResult(error: JsonObject?, partialPath: String): BrowseResult? {
    if (error == null || error.wireText("_tag") != "FilesystemBrowseError" || !error.wireTrue("pathMissing")) return null
    return BrowseResult(error.wireText("parentPath") ?: partialPath, emptyList(), pathMissing = true)
}

private fun phase(value: String?): ClonePhase? = when (value) {
    "running" -> ClonePhase.Running; "done" -> ClonePhase.Done; "failed" -> ClonePhase.Failed; "cancelled" -> ClonePhase.Cancelled; else -> null
}
private fun stage(value: String?): CloneStage = when (value) {
    "counting" -> CloneStage.Counting; "receiving" -> CloneStage.Receiving; "resolving" -> CloneStage.Resolving
    "checkout" -> CloneStage.Checkout; else -> CloneStage.Connecting
}

/** One `subscribeProjectClones` value: the full list of tracked clones, by project id. Unknown phases are skipped. */
internal fun projectClones(value: JsonElement): Map<String, ProjectCloneProgress> =
    (value as? JsonArray).orEmpty().mapNotNull { element ->
        val row = element as? JsonObject ?: return@mapNotNull null
        ProjectCloneProgress(
            projectId = row.wireText("projectId") ?: return@mapNotNull null,
            remoteUrl = row.wireText("remoteUrl").orEmpty(),
            destinationPath = row.wireText("destinationPath").orEmpty(),
            repository = repositoryInfo(row["repository"]),
            phase = phase(row.wireText("phase")) ?: return@mapNotNull null,
            stage = stage(row.wireText("stage")),
            percent = (row["percent"] as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull?.toInt()?.coerceIn(0, 100),
            detail = row["detail"].optionText(),
            stalled = row.wireTrue("stalled"),
            error = row["error"].optionText(),
            sequence = (row["sequence"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull ?: 0L,
        )
    }.associateBy { it.projectId }

/** `projects.mutate` `project.create` (T3 `createProject` with `createWorkspaceRootIfMissing`). */
internal fun projectCreatePayload(commandId: String, projectId: String, title: String, workspaceRoot: String): JsonObject = buildJsonObject {
    put("type", "project.create"); put("commandId", commandId); put("projectId", projectId); put("title", title)
    put("workspaceRoot", workspaceRoot); put("createWorkspaceRootIfMissing", true); put("defaultModelSelection", JsonNull)
}

/** `projects.mutate` `project.delete` (no `force`: a project with threads is refused, never wiped). */
internal fun projectDeletePayload(commandId: String, projectId: String): JsonObject = buildJsonObject {
    put("type", "project.delete"); put("commandId", commandId); put("projectId", projectId)
}

/** `useProjectsFolder` asks for the user's projects folder (`newProjectDestination`); older servers ignore it and use `newProjectsRoot`. */
internal fun createNewProjectPayload(name: String): JsonObject = buildJsonObject { put("name", name); put("useProjectsFolder", true) }

/** `projects.createNew` reply; `commitError` is a non-blocking warning. */
internal fun createdProject(reply: JsonElement): CreatedProject {
    val row = reply as? JsonObject ?: error("Invalid project reply")
    return CreatedProject(row.wireText("projectId") ?: error("Invalid project reply"), row.wireText("workspaceRoot").orEmpty(), row["commitError"].optionText())
}

/** `projectClone.start` as T3 mobile sends it: only `remoteUrl` names the repository, so the URL shown is the URL cloned. */
internal fun projectCloneStartPayload(projectId: String, title: String, createdAt: String, remoteUrl: String, destinationPath: String): JsonObject =
    buildJsonObject {
        put("projectId", projectId); put("title", title); put("createdAt", createdAt)
        put("remoteUrl", remoteUrl); put("destinationPath", destinationPath)
    }

/**
 * The add-project source after a `settingsUpdated` [settings]: the last config with its settings replaced, or the settings alone
 * when no config arrived yet (never dropped; the next snapshot replaces it whole).
 */
internal fun addProjectSourceWithSettings(source: JsonObject?, settings: JsonObject): JsonObject = JsonObject(source.orEmpty() + ("settings" to settings))

/** `OrchestrationProject.repositoryIdentity.canonicalKey` (optional, nullable, additive fields ignored); null when absent or blank. */
internal fun projectRepositoryKey(project: JsonObject): String? =
    (project["repositoryIdentity"] as? JsonObject)
        // Tolerates an Effect Option encoding of the identity too.
        ?.let { identity -> if (identity.wireText("_tag") == "Some") identity["value"] as? JsonObject else identity }
        ?.wireText("canonicalKey")

internal fun projectClonePayload(projectId: String): JsonObject = buildJsonObject { put("projectId", projectId) }

/** `projectClone.cancel` / `retry` reply `{applied}`. */
internal fun cloneApplied(reply: JsonElement): Boolean = (reply as? JsonObject)?.wireTrue("applied") == true

/** A typed failure's reason: its `message`, else `detail` (T3 `SourceControlRepositoryError` sends only `detail`), else null. */
internal fun refusalReason(error: JsonObject?): String? =
    (error?.wireText("message") ?: error?.wireText("detail"))?.take(300)

/**
 * Why a command on a run was refused, or null when the server gave no reason meant for people: T3's dispatch error always
 * has a general `message` and adds `detail` only for a real reason. A missing permission is named in `message`.
 */
internal fun runRefusalReason(error: JsonObject?): String? = when (error?.wireText("_tag")) {
    "OrchestrationV2DispatchCommandError" -> error.wireText("detail")
    "EnvironmentAuthorizationError" -> error.wireText("message")
    else -> null
}?.take(300)
