package com.tajchert.trefoil.core.model

/** An MCP server T3 Code itself gives every agent on a machine. [summary] is its command line or URL, never a secret. */
data class McpServerEntry(val name: String, val enabled: Boolean, val summary: String)

/**
 * An MCP server an agent's own config names. [agents] are the agents that name it, [summary] is null when T3 cannot use
 * its transport or no config names it any more, and [off] means agents running in T3 Code skip it. A server with
 * [addedToT3] is switched with T3's own entry of that name instead.
 */
data class AgentMcpEntry(val name: String, val agents: List<String>, val summary: String?, val off: Boolean, val addedToT3: Boolean)

/**
 * A machine's MCP servers. [agentServers] is null when they were not read: without `providers:manage`, or when the
 * server could not read its agents' configs ([agentServersError]).
 */
data class McpSettings(val servers: List<McpServerEntry>, val agentServers: List<AgentMcpEntry>?, val agentServersError: String? = null)

/** Why MCP servers could not be read or changed, in words for the screen. */
class McpSettingsException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)
