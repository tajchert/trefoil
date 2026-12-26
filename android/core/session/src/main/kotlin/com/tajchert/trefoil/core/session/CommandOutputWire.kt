package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.ClientState
import com.tajchert.trefoil.core.model.CommandOutputFrame
import com.tajchert.trefoil.core.model.CommandOutputTarget
import com.tajchert.trefoil.core.model.ConnectionStatus
import kotlinx.serialization.json.*

/** Capability `environment.capabilities.commandOutputStreaming`: only a JSON `true` means the server has `orchestration.subscribeCommandOutput`. */
internal fun commandOutputStreamingCapability(config: JsonObject): Boolean =
    ((config["environment"] as? JsonObject)?.get("capabilities") as? JsonObject)?.jsonLiteralTrue("commandOutputStreaming") == true

/** One `orchestration.subscribeCommandOutput` item; null for one this client cannot read, which is skipped. */
internal fun commandOutputFrame(value: JsonElement): CommandOutputFrame? {
    val frame = value as? JsonObject ?: return null
    fun text(key: String) = (frame[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    val replace = when (text("kind")) { "replace" -> true; "append" -> false; else -> return null }
    return CommandOutputFrame(
        replace = replace, text = text("text") ?: return null, truncated = frame.jsonLiteralTrue("truncated"),
        running = (frame["running"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull != false,
        outputTruncated = "savedOutputPath" in frame, savedOutputPath = text("savedOutputPath")?.ifEmpty { null },
    )
}

/** The conversation [target] is shown in (selected, or in the inspector) is open on its connected environment, which streams output. */
internal fun ClientState.showsCommandOutput(target: CommandOutputTarget): Boolean =
    connection == ConnectionStatus.Connected && commandOutputStreamingSupported && environment?.id == target.environmentId &&
        (selectedThreadId == target.viewedThreadId || inspector?.threadId == target.viewedThreadId)
