package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

class McpSettingsTest {
    @get:Rule val timeout: Timeout = Timeout.seconds(30)

    private class Request(val ws: WebSocket, val id: String, val payload: JsonObject)

    private class Fixture : AutoCloseable {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = T3Client(scope)
        val server = MockWebServer()
        @Volatile var permissions = """["orchestration:read","orchestration:operate","settings:write","providers:manage"]"""
        @Volatile var capabilities = """{"agentMcpServerUpdates":true}"""
        /** What `server.getSettings` answers. */
        @Volatile var settings = SETTINGS
        val updates = Channel<Request>(Channel.UNLIMITED)
        val reads = java.util.concurrent.CopyOnWriteArrayList<String>()
        init {
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when {
                    request.path == "/.well-known/t3/environment" -> json("""{"environmentId":"env","orchestrationProtocolVersion":2}""")
                    request.path == "/api/auth/session" -> json("""{"authenticated":true,"permissions":$permissions}""")
                    request.path == "/api/auth/websocket-ticket/rpc" -> json("""{"ticket":"rpc"}""")
                    request.path.orEmpty().startsWith("/ws?") -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val frame = EffectRpc.decode(text).single()
                            if (frame.string("_tag") != "Request") return
                            val id = frame.string("id")
                            when (val tag = frame.string("tag")) {
                                "server.getConfig" -> complete(webSocket, id, config())
                                "subscribeServerConfig" -> chunk(webSocket, id, """{"version":1,"type":"snapshot","config":${config()}}""")
                                "server.getSettings" -> { reads += tag; complete(webSocket, id, settings) }
                                "tools.agentMcpServers" -> { reads += tag; complete(webSocket, id, AGENTS) }
                                "server.updateSettings" -> updates.trySend(Request(webSocket, id, frame.obj("payload")))
                                "orchestration.subscribeShell" -> chunk(webSocket, id, """{"kind":"snapshot","snapshot":{"projects":[],"threads":[]}},{"kind":"synchronized"}""")
                            }
                        }
                    })
                    else -> MockResponse().setResponseCode(404)
                }
            }
            server.start()
        }
        private fun config() = """{"environment":{"capabilities":$capabilities},"providers":[],"settings":{}}"""
        suspend fun connect() {
            client.connect(SavedEnvironment("env", "Fixture", server.url("/").toString(), "bearer-secret"))
            withTimeout(5000) { client.state.first { it.canWriteThreads && it.shellLive } }
        }
        override fun close() { client.close(); scope.cancel(); server.shutdown() }
        companion object {
            fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
            fun complete(ws: WebSocket, id: String, value: String) { ws.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Success","value":$value}}""") }
            fun reject(ws: WebSocket, id: String) { ws.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Failure","cause":[{"_tag":"Fail","error":{"_tag":"ServerSettingsError"}}]}}""") }
            fun chunk(ws: WebSocket, id: String, value: String) { ws.send("""{"_tag":"Chunk","requestId":"$id","values":[$value]}""") }
        }
    }

    private fun parsed(json: String) = Json.parseToJsonElement(json).jsonObject

    @Test fun commandLinesAndUrlsShowOnlyWhatCannotBeASecret() {
        fun stdio(command: String, vararg args: String) = mcpTransportSummary(buildJsonObject {
            put("type", "stdio"); put("command", command); put("args", JsonArray(args.map(::JsonPrimitive)))
        })
        fun http(url: String) = mcpTransportSummary(buildJsonObject { put("type", "http"); put("url", url) })
        assertEquals("npx -y files-mcp", stdio("npx", "-y", "files-mcp", "--api-key", "sk-secret"))
        assertEquals("uvx @scope/server@1.2.3", stdio("/opt/homebrew/bin/uvx", "@scope/server@1.2.3"))
        assertEquals("a flag's value may be a secret", "npx", stdio("npx", "--token", "abc123", "files-mcp"))
        assertEquals("npx", stdio("npx", "-y", "TOKEN=abc123"))
        assertEquals("server", stdio("/srv/bin/server", "--token=sk-secret", "sk-secret"))
        assertEquals("run-mcp", stdio("run-mcp --password hunter2"))
        assertEquals("https://jira.example:8443/mcp", http("https://user:pass@jira.example:8443/mcp?key=sk-secret#t=1"))
        assertEquals("https://hooks.example/mcp/s/.../sse", http("https://hooks.example/mcp/s/NmQ1ZjM4ZTEtOTk2Yy00YzEwLWIz/sse"))
        assertEquals("https://docs.example", http("https://docs.example"))
        assertEquals("an address that does not parse shows nothing", "", http("sk-secret"))
    }

    @Test fun rowsNeverCarrySecretsAndNamesThatAreOffStayListed() {
        val settings = parsed(SETTINGS)
        assertEquals(listOf(McpServerEntry("docs", false, "https://docs.example/mcp"), McpServerEntry("Files", true, "npx -y files-mcp")), mcpServerEntries(settings))
        assertNull(mcpServerEntries(parsed("""{"favorites":[]}""")))
        assertEquals(listOf(
            AgentMcpEntry("docs", listOf("claudeAgent"), "https://docs.example/mcp", off = false, addedToT3 = true),
            AgentMcpEntry("gone", emptyList(), null, off = true, addedToT3 = false),
            AgentMcpEntry("jira", listOf("claudeAgent", "codex"), "https://jira.example/mcp", off = true, addedToT3 = false),
        ), agentMcpEntries(parsed(AGENTS), settings))
        assertNull(agentMcpEntries(parsed("""{"unexpected":true}"""), settings))
    }

    @Test fun readsBothListsAndOnlyT3ServersWithoutProviderManagement() = runBlocking {
        Fixture().use { f ->
            f.connect()
            val both = f.client.readMcpSettings("env")
            assertEquals(listOf("docs", "Files"), both.servers.map { it.name })
            assertEquals(listOf("docs", "gone", "jira"), both.agentServers?.map { it.name })
            assertFalse(both.toString().contains("SECRET"))
            f.client.disconnect()
            f.permissions = """["orchestration:read","orchestration:operate","settings:write"]"""
            f.connect(); f.reads.clear()
            val own = f.client.readMcpSettings("env")
            assertNull(own.agentServers); assertNull(own.agentServersError)
            assertEquals(listOf("server.getSettings"), f.reads.toList())
            assertTrue(runCatching { f.client.setMcpServerEnabled("env", "Files", false) }.isFailure)
            assertTrue(f.updates.tryReceive().isFailure)
        }
    }

    @Test fun olderServersWithoutTheFieldSaySoAndSendNothing() = runBlocking {
        Fixture().use { f ->
            f.settings = """{"favorites":[]}"""
            f.connect()
            val failure = runCatching { f.client.readMcpSettings("env") }.exceptionOrNull()
            assertEquals("This T3 server is too old to manage MCP servers here.", failure?.message)
            assertTrue(runCatching { f.client.setMcpServerEnabled("env", "Files", false) }.isFailure)
            assertTrue(f.updates.tryReceive().isFailure)
        }
    }

    @Test fun switchingAT3ServerSendsItsStoredEntryOnceWithOnlyEnabledChanged() = runBlocking {
        Fixture().use { f ->
            f.connect()
            val write = async { f.client.setMcpServerEnabled("env", "Files", false) }
            val request = withTimeout(5000) { f.updates.receive() }
            assertEquals(parsed("""{"patch":{"mcpServers":{"Files":{"enabled":false,"future":1,"transport":{"type":"stdio","command":"npx","args":["-y","files-mcp"],"env":[{"name":"KEY","value":"","valueRedacted":true}]}}}}}"""), request.payload)
            Fixture.complete(request.ws, request.id, f.settings)
            write.await()
            delay(100); assertTrue(f.updates.tryReceive().isFailure)
        }
    }

    @Test fun agentServersUseTheOneNameUpdateOrTheWholeListOnOlderServers() = runBlocking {
        Fixture().use { f ->
            f.connect()
            suspend fun sent(name: String, off: Boolean): JsonObject = coroutineScope {
                val write = async { f.client.setAgentMcpServerOff("env", name, off) }
                val request = withTimeout(5000) { f.updates.receive() }
                Fixture.complete(request.ws, request.id, f.settings)
                write.await()
                request.payload
            }
            assertEquals(parsed("""{"patch":{"setAgentMcpServerOff":{"name":"jira","off":false}}}"""), sent("jira", false))
            f.client.disconnect()
            f.capabilities = "{}"
            f.connect()
            assertEquals(parsed("""{"patch":{"disabledAgentMcpServers":["gone","docs"]}}"""), sent("jira", false))
            assertEquals(parsed("""{"patch":{"disabledAgentMcpServers":["jira","gone","docs","new"]}}"""), sent("new", true))
        }
    }

    @Test fun rejectedAndUnansweredChangesAreReportedAndNeverResent() = runBlocking {
        Fixture().use { f ->
            f.connect()
            val rejected = async { runCatching { f.client.setMcpServerEnabled("env", "docs", true) } }
            val first = withTimeout(5000) { f.updates.receive() }
            Fixture.reject(first.ws, first.id)
            assertEquals("T3 rejected the change.", rejected.await().exceptionOrNull()?.message)
            val lost = async { runCatching { f.client.setMcpServerEnabled("env", "docs", true) } }
            withTimeout(5000) { f.updates.receive() }
            f.client.disconnect()
            assertEquals("The change was not confirmed. Check the list before trying again.", lost.await().exceptionOrNull()?.message)
            assertTrue(runCatching { f.client.setMcpServerEnabled("env", "docs", true) }.isFailure)
            assertTrue(runCatching { f.client.readMcpSettings("env") }.isFailure)
            f.connect()
            delay(100); assertTrue(f.updates.tryReceive().isFailure)
        }
    }

    private companion object {
        const val SETTINGS = """{"mcpServers":{"Files":{"enabled":true,"future":1,"transport":{"type":"stdio","command":"npx","args":["-y","files-mcp"],"env":[{"name":"KEY","value":"","valueRedacted":true}]}},"docs":{"enabled":false,"transport":{"type":"http","url":"https://docs.example/mcp","headers":[{"name":"Authorization","value":"SECRET"}]}}},"disabledAgentMcpServers":["jira","gone","docs"],"projectSettingsOverrides":{}}"""
        const val AGENTS = """{"servers":[{"name":"jira","transport":{"type":"http","url":"https://jira.example/mcp"},"sources":[{"agent":"claudeAgent"}]},{"name":"jira","sources":[{"agent":"codex"},{"agent":"claudeAgent"}]},{"name":"docs","transport":{"type":"http","url":"https://docs.example/mcp"},"sources":[{"agent":"claudeAgent"}]}]}"""
    }
}
