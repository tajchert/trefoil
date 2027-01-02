package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.ThreadDelegatedFrom
import com.tajchert.trefoil.core.model.ThreadLinkOrigin
import com.tajchert.trefoil.core.model.ThreadWorkspaceMove
import com.tajchert.trefoil.core.model.ThreadWorkspaceTarget
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/* Wire shapes from T3 Code `packages/contracts` (`rpc.ts`, `filesystem.ts`, `orchestrationV2.ts`, `environment.ts`) (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */

private fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
private fun JsonObject.literalTrue(key: String): Boolean = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true

/** `environment.capabilities.threadWorkspaceMoves`: JSON `true` only; absent, quoted or any other value reads as unsupported. */
internal fun threadWorkspaceMovesSupported(config: JsonObject): Boolean =
    ((config["environment"] as? JsonObject)?.get("capabilities") as? JsonObject)?.literalTrue("threadWorkspaceMoves") == true

/** `ServerConfig.scratchWorkspaceRoot` (optional, trimmed non-empty); null when absent or not a string. */
internal fun scratchWorkspaceRoot(config: JsonObject): String? = config.text("scratchWorkspaceRoot")?.trim()

/** T3 `normalizeProjectPathForComparison` (`packages/shared/src/path.ts`): trimmed, trailing separators dropped (roots kept);
 *  Windows drive and UNC paths compare case-blind with `\\`. */
internal fun normalizeProjectPath(path: String): String {
    val value = path.trim()
    val root = value == "/" || value == "\\" || Regex("""^[a-zA-Z]:[/\\]$""").matches(value)
    val normalized = if (value.isEmpty() || root) value else {
        val trimmed = if (value.startsWith("/")) value.trimEnd('/') else value.trimEnd('/', '\\')
        when {
            trimmed.isEmpty() -> value
            Regex("""^[a-zA-Z]:$""").matches(trimmed) -> "$trimmed\\"
            else -> trimmed
        }
    }
    val windows = Regex("""^[a-zA-Z]:([/\\]|$)""").containsMatchIn(normalized) || normalized.startsWith("\\\\")
    return if (windows) normalized.replace('/', '\\').lowercase() else normalized
}

/** T3 `isScratchProject`: the wire's `isScratch: true`, or a workspace root equal to the server's [scratchRoot]. */
internal fun isScratchProject(workspaceRoot: String, wireScratch: Boolean, scratchRoot: String?): Boolean =
    wireScratch || (scratchRoot != null && workspaceRoot.isNotBlank() && normalizeProjectPath(workspaceRoot) == normalizeProjectPath(scratchRoot))

/** T3 `linkOrigin`; null when absent, null, or without a session id (malformed). */
internal fun threadLinkOrigin(value: JsonElement?): ThreadLinkOrigin? {
    val origin = value as? JsonObject ?: return null
    origin.text("sessionId") ?: return null
    return ThreadLinkOrigin(label = origin.text("label").orEmpty(), access = origin.text("access"), adopted = origin.literalTrue("adopted"))
}

/** T3 `delegatedFrom`; null when absent or null (MCP-launched threads store `null`). A row missing its ids still counts as delegated. */
internal fun threadDelegatedFrom(value: JsonElement?): ThreadDelegatedFrom? {
    val from = value as? JsonObject ?: return null
    return ThreadDelegatedFrom(environmentId = from.text("environmentId").orEmpty(), threadId = from.text("threadId").orEmpty(), title = from.text("title").orEmpty(),
        claimId = from.text("claimId"))
}

/** Typed `threads.moveWorkspace` failures that mean the server refused; anything else (a defect) is an unknown outcome. */
internal val WORKSPACE_MOVE_ERROR_TAGS = setOf("OrchestrationDispatchCommandError", "EnvironmentAuthorizationError")
/** Typed `threadHandoff.adopt` failures that mean the server refused. */
internal val HANDOFF_ADOPT_ERROR_TAGS = setOf("ThreadHandoffError", "EnvironmentAuthorizationError")

/**
 * T3 `ThreadWorkspaceService.moveWorkspace` fails this way after the thread already moved (updating its scheduled tasks
 * failed). The message is the only marker on the wire.
 */
internal fun isPartialWorkspaceMove(message: String): Boolean = message.startsWith("The thread moved, but ")

/** `threads.moveWorkspace` payload `{threadId, target}`. */
internal fun threadMoveWorkspacePayload(threadId: String, target: ThreadWorkspaceTarget): JsonObject = buildJsonObject {
    put("threadId", threadId)
    put("target", buildJsonObject {
        when (target) {
            is ThreadWorkspaceTarget.Project -> { put("type", "project"); put("projectId", target.projectId) }
            ThreadWorkspaceTarget.Scratch -> put("type", "scratch")
            is ThreadWorkspaceTarget.Directory -> { put("type", "directory"); put("path", target.path.trim()) }
            is ThreadWorkspaceTarget.ProjectDirectory -> { put("type", "project-directory"); put("path", target.path.trim()) }
        }
    })
}

/** `threads.moveWorkspace` success `{projectId, cwd}`; null when either is missing. */
internal fun threadWorkspaceMove(value: JsonElement): ThreadWorkspaceMove? {
    val reply = value as? JsonObject ?: return null
    return ThreadWorkspaceMove(reply.text("projectId") ?: return null, reply.text("cwd") ?: return null)
}

/** `threadHandoff.adopt` payload. */
internal fun threadHandoffAdoptPayload(threadId: String): JsonObject = buildJsonObject { put("threadId", threadId) }

/** `filesystem.getMetadata` payload for one absolute path. */
internal fun filesystemMetadataPayload(path: String): JsonObject = buildJsonObject {
    put("paths", buildJsonArray { add(JsonPrimitive(path.trim())) })
}

/**
 * `filesystem.getMetadata` success for a single-path request: true when the entry is a directory, false when it is JSON
 * null (missing, unreadable, unsupported) or a `file`/`other`. Anything else is malformed and throws, so callers take the
 * failed-check path instead of reading it as missing.
 */
internal fun filesystemPathIsDirectory(value: JsonElement): Boolean {
    val entries = (value as? JsonObject)?.get("entries") as? JsonArray ?: error("Could not check the folder.")
    check(entries.size == 1) { "Could not check the folder." }
    val entry = entries.single()
    if (entry is JsonNull) return false
    return when ((entry as? JsonObject)?.text("kind")) {
        "directory" -> true
        "file", "other" -> false
        else -> error("Could not check the folder.")
    }
}
