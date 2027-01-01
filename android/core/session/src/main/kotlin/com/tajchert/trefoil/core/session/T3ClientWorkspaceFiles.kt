package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.WorkspaceEntry
import com.tajchert.trefoil.core.model.WorkspaceFileContent
import com.tajchert.trefoil.core.model.WorkspaceFilesException
import com.tajchert.trefoil.core.model.WorkspaceFilesFailure
import com.tajchert.trefoil.core.model.WorkspaceListing
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/* Workspace file RPCs from T3 Code `packages/contracts` (`project.ts`, `rpc.ts` WS_METHODS `projects.listEntries`,
 * `projects.searchEntries`, `projects.readFile`) at upstream 53262fd9d93 (MIT). Contract: protocol/WORKSPACE_FILES.md.
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 *
 * Reads only: `projects.writeFile` and the other mutating project methods are never called. Nothing here logs or
 * keeps a path or file content in an exception message.
 */

internal const val WORKSPACE_LIST_TAG = "projects.listEntries"
internal const val WORKSPACE_SEARCH_TAG = "projects.searchEntries"
internal const val WORKSPACE_READ_TAG = "projects.readFile"

/** Upstream `ProjectSearchEntriesInput` caps: query 256 characters, limit 200. */
internal const val WORKSPACE_SEARCH_QUERY_MAX = 256
internal const val WORKSPACE_SEARCH_LIMIT_MAX = 200
/** Upstream `ProjectReadFileInput.relativePath` cap. */
internal const val WORKSPACE_PATH_MAX = 4096

private fun JsonObject.wireText(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
/** A JSON boolean only; a quoted "true" is not one. */
private fun JsonObject.wireFlag(key: String): Boolean? = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull

/** Sent as it is: a folder name may begin or end with a space (T3 a6d5ca38585). */
private fun requireCwd(cwd: String): String {
    if (cwd.isBlank() || cwd.any { it.isISOControl() }) throw WorkspaceFilesException(WorkspaceFilesFailure.Missing, "This thread has no workspace folder")
    return cwd
}

/** A workspace-relative path: not absolute (`/x`, `\\x`) and with no `..` segment. The server confines paths too; this keeps a stray row from being shown as an in-workspace file. */
internal fun isWorkspaceRelative(path: String): Boolean =
    !path.startsWith("/") && !path.startsWith("\\") && path.split('/', '\\').none { it == ".." }

private fun requireRelativePath(path: String): String {
    if (path.isEmpty() || path.length > WORKSPACE_PATH_MAX || path.any { it.isISOControl() } || !isWorkspaceRelative(path)) {
        throw WorkspaceFilesException(WorkspaceFilesFailure.NotAFile, "That is not a file path")
    }
    return path
}

/** `projects.listEntries` payload; [directoryPath] "" lists the root, otherwise a workspace-relative directory. */
internal fun workspaceListPayload(cwd: String, directoryPath: String): JsonObject {
    if (directoryPath.length > WORKSPACE_PATH_MAX || directoryPath.any { it.isISOControl() } || !isWorkspaceRelative(directoryPath)) {
        throw WorkspaceFilesException(WorkspaceFilesFailure.NotAFile, "That is not a folder path")
    }
    return buildJsonObject { put("cwd", requireCwd(cwd)); put("directoryPath", directoryPath) }
}

/** `projects.searchEntries` payload: the query is cut to 256 characters and the limit kept within 1..200. */
internal fun workspaceSearchPayload(cwd: String, query: String, limit: Int): JsonObject = buildJsonObject {
    put("cwd", requireCwd(cwd))
    put("query", query.trim().take(WORKSPACE_SEARCH_QUERY_MAX))
    put("limit", limit.coerceIn(1, WORKSPACE_SEARCH_LIMIT_MAX))
}

/** `projects.readFile` payload (no `allowMissing`: a missing file is an error here). */
internal fun workspaceReadPayload(cwd: String, relativePath: String): JsonObject =
    buildJsonObject { put("cwd", requireCwd(cwd)); put("relativePath", requireRelativePath(relativePath)) }

/**
 * `ProjectListEntriesResult` / `ProjectSearchEntriesResult`. Lenient on purpose: a row without a usable `path` or with
 * an unknown `kind` is skipped (additive upstream kinds), absent `truncated` reads as false.
 */
internal fun workspaceListing(reply: JsonElement): WorkspaceListing {
    val root = reply as? JsonObject ?: throw WorkspaceFilesException(WorkspaceFilesFailure.Unavailable, "The server sent an unreadable file list")
    val rows = root["entries"] as? JsonArray ?: throw WorkspaceFilesException(WorkspaceFilesFailure.Unavailable, "The server sent an unreadable file list")
    val entries = rows.mapNotNull { row ->
        val entry = row as? JsonObject ?: return@mapNotNull null
        // An absolute or `..` row is not a workspace entry: dropped, never trimmed into one.
        val path = entry.wireText("path")?.takeIf { isWorkspaceRelative(it) }?.trimEnd('/')?.takeIf { it.isNotEmpty() && it.none { c -> c.isISOControl() } } ?: return@mapNotNull null
        when (entry.wireText("kind")) {
            "directory" -> WorkspaceEntry(path, isDirectory = true, ignored = entry.wireFlag("ignored") == true)
            "file" -> WorkspaceEntry(path, isDirectory = false, ignored = entry.wireFlag("ignored") == true)
            else -> null
        }
    }
    return WorkspaceListing(entries, truncated = root.wireFlag("truncated") == true)
}

/** `ProjectReadFileResult`; `contents` is required, the size defaults to its UTF-8 length. */
internal fun workspaceFileContent(reply: JsonElement, requestedPath: String): WorkspaceFileContent {
    val root = reply as? JsonObject ?: throw WorkspaceFilesException(WorkspaceFilesFailure.Unavailable, "The server sent an unreadable file")
    val contents = root.wireText("contents") ?: throw WorkspaceFilesException(WorkspaceFilesFailure.Unavailable, "The server sent an unreadable file")
    if (root.wireFlag("exists") == false) throw WorkspaceFilesException(WorkspaceFilesFailure.Missing, "That file no longer exists")
    return WorkspaceFileContent(
        relativePath = root.wireText("relativePath")?.takeIf { it.isNotBlank() } ?: requestedPath,
        contents = contents,
        byteLength = (root["byteLength"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.coerceAtLeast(0) ?: contents.toByteArray().size.toLong(),
        truncated = root.wireFlag("truncated") == true,
        readOnly = root.wireFlag("readOnly") == true,
    )
}

/**
 * A typed server `Fail` for [tag] as a [WorkspaceFilesException]. Upstream `ProjectReadFileError.failure` and
 * `ProjectEntriesFailure` literals pick the case; an unknown tag or literal is [WorkspaceFilesFailure.Unavailable].
 * The server's own message (it names host paths) is dropped.
 */
internal fun workspaceRejection(tag: String, error: JsonObject?): WorkspaceFilesException {
    val failure = error?.wireText("failure")
    return when {
        error?.wireText("_tag") == "EnvironmentAuthorizationError" ->
            WorkspaceFilesException(WorkspaceFilesFailure.NotAllowed, "This machine does not allow browsing its files")
        failure == "workspace_path_outside_root" || failure == "resolved_path_outside_root" ->
            WorkspaceFilesException(WorkspaceFilesFailure.OutsideWorkspace, "That path is outside the workspace")
        failure == "path_not_file" -> WorkspaceFilesException(WorkspaceFilesFailure.NotAFile, "That is not a file")
        failure == "binary_file" -> WorkspaceFilesException(WorkspaceFilesFailure.Binary, "This file contains binary data and cannot be shown as text.")
        failure == "workspace_root_not_found" || failure == "workspace_root_not_directory" ->
            WorkspaceFilesException(WorkspaceFilesFailure.Missing, "The workspace folder is missing on this machine")
        tag == WORKSPACE_READ_TAG -> WorkspaceFilesException(WorkspaceFilesFailure.Unavailable, "The file could not be read")
        else -> WorkspaceFilesException(WorkspaceFilesFailure.Unavailable, "The folder could not be listed")
    }
}
