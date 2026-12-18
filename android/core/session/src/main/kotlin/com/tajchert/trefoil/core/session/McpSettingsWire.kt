/* MCP server settings adapted from T3 Code `ToolsSettingsPanel` and `shared/agentTools` (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.AgentMcpEntry
import com.tajchert.trefoil.core.model.McpServerEntry
import kotlinx.serialization.json.*

private fun JsonElement?.asObject(): JsonObject? = this as? JsonObject
private fun JsonElement?.asText(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonElement?.asFlag(): Boolean? = (this as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
private fun JsonElement?.asTexts(): List<String> = (this as? JsonArray)?.mapNotNull { it.asText() }.orEmpty()

/** A row's command line or URL; `env`, `headers` and `oauth` are never read. */
internal fun mcpTransportSummary(transport: JsonObject): String = when (transport["type"].asText()) {
    "stdio" -> (listOfNotNull(transport["command"].asText()) + transport["args"].asTexts()).joinToString(" ")
    else -> transport["url"].asText().orEmpty()
}

/** The settings' own servers by name, or null when the server does not have the field (too old for this screen). */
internal fun mcpServerEntries(settings: JsonObject): List<McpServerEntry>? = settings["mcpServers"].asObject()?.mapNotNull { (name, value) ->
    val config = value.asObject() ?: return@mapNotNull null
    McpServerEntry(name, config["enabled"].asFlag() ?: true, config["transport"].asObject()?.let(::mcpTransportSummary).orEmpty())
}?.sortedBy { it.name.lowercase() }

/** Whether T3 itself gives agents a server named [name], on the environment or in any project (T3 `isT3McpServer`). */
private fun isT3McpServer(settings: JsonObject, name: String): Boolean =
    settings["mcpServers"].asObject()?.containsKey(name) == true ||
        settings["projectSettingsOverrides"].asObject()?.values?.any { project ->
            project.asObject()?.get("mcpServers").asObject()?.get(name).asObject()?.containsKey("transport") == true
        } == true

/** The switched-off agent server names, as stored. */
internal fun disabledAgentMcpServers(settings: JsonObject): List<String> = settings["disabledAgentMcpServers"].asTexts()

/**
 * `tools.agentMcpServers` joined with the settings: what agents configure, plus names switched off that no config names
 * (they can come from a file T3 does not read), so they can be turned back on. Null when [reply] is not that shape.
 */
internal fun agentMcpEntries(reply: JsonObject, settings: JsonObject): List<AgentMcpEntry>? {
    val servers = reply["servers"] as? JsonArray ?: return null
    val disabled = disabledAgentMcpServers(settings).toSet()
    fun entry(name: String, agents: List<String>, summary: String?): AgentMcpEntry {
        val ofT3 = isT3McpServer(settings, name)
        return AgentMcpEntry(name, agents, summary, off = name in disabled && !ofT3, addedToT3 = ofT3)
    }
    // A name configured in several places is one switch, so it is one row.
    val found = servers.mapNotNull { it.asObject() }.filter { it["name"].asText() != null }.groupBy { it["name"].asText()!! }.map { (name, rows) ->
        val agents = rows.flatMap { row -> (row["sources"] as? JsonArray)?.mapNotNull { it.asObject()?.get("agent").asText() }.orEmpty() }.distinct()
        entry(name, agents, rows.firstNotNullOfOrNull { it["transport"].asObject() }?.let(::mcpTransportSummary))
    }
    val unlisted = disabled.filter { name -> found.none { it.name == name } }.map { entry(it, emptyList(), null) }.filter { it.off }
    return (found + unlisted).sortedBy { it.name.lowercase() }
}

/** The patch that flips one of T3's servers, keeping the rest of its stored entry, or null when it is gone. */
internal fun mcpServerEnabledPatch(settings: JsonObject, name: String, enabled: Boolean): JsonObject? {
    val config = settings["mcpServers"].asObject()?.get(name).asObject() ?: return null
    return buildJsonObject { put("patch", buildJsonObject { put("mcpServers", buildJsonObject {
        put(name, JsonObject(config + ("enabled" to JsonPrimitive(enabled))))
    }) }) }
}

internal fun agentMcpServerOffPatch(name: String, off: Boolean): JsonObject = buildJsonObject {
    put("patch", buildJsonObject { put("setAgentMcpServerOff", buildJsonObject { put("name", name); put("off", off) }) })
}

/** For servers without `agentMcpServerUpdates`: the whole list, built from [settings] read just before. */
internal fun agentMcpServersOffListPatch(settings: JsonObject, name: String, off: Boolean): JsonObject {
    val others = disabledAgentMcpServers(settings).filterNot { it == name }
    return buildJsonObject { put("patch", buildJsonObject {
        put("disabledAgentMcpServers", JsonArray((if (off) others + name else others).map(::JsonPrimitive)))
    }) }
}
