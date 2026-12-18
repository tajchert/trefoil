package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** `provider.mcpSignIn.*`: notice targets, payloads, replies, and the send-once session calls. */
class McpSignInSessionTest {
    private fun json(value: String) = Json.parseToJsonElement(value).jsonObject
    private val target = McpSignInTarget("t", "pt", "linear")

    @Test fun noticesCarryTheirSignInTarget() {
        val projection = json("""{"thread":{"id":"t"},"turnItems":[
            {"id":"n1","type":"system_notice","message":"Sign in","providerThreadId":"pt","mcpSignIn":{"server":" linear "}},
            {"id":"n2","type":"system_notice","message":"No provider thread","mcpSignIn":{"server":"linear"}},
            {"id":"n3","type":"system_notice","message":"Blank","providerThreadId":"pt","mcpSignIn":{"server":"  "}},
            {"id":"n4","type":"system_notice","message":"Plain","providerThreadId":"pt"},
            {"id":"n5","type":"notification","detail":"x","providerThreadId":"pt","mcpSignIn":{"server":"linear"}},
            {"id":"n6","type":"system_notice","message":"Other thread","threadId":"t2","providerThreadId":"pt","mcpSignIn":{"server":"x"}},
            {"id":"n7","type":"system_notice","message":"Long","providerThreadId":"pt","mcpSignIn":{"server":"${"s".repeat(257)}"}}]}""")
        val byId = toolActivities(projection).associate { it.id to it.mcpSignIn }
        assertEquals(McpSignInTarget("t", "pt", "linear"), byId["n1"])
        assertNull("T3 shows no action without a provider thread", byId["n2"])
        assertNull(byId["n3"]); assertNull(byId["n4"]); assertNull(byId["n5"]); assertNull(byId["n7"])
        assertEquals(McpSignInTarget("t2", "pt", "x"), byId["n6"])
    }

    @Test fun payloadsRepliesAndRefusals() {
        assertEquals(json("""{"threadId":"t","providerThreadId":"pt","server":"linear"}"""), mcpSignInStartPayload(target))
        assertEquals(json("""{"threadId":"t","providerThreadId":"pt","server":"linear","callbackUrl":"http://127.0.0.1:1/cb?code=c"}"""),
            mcpSignInCompletePayload(target, " http://127.0.0.1:1/cb?code=c\n"))
        assertEquals(McpSignInStart("https://auth.example/a", null), mcpSignInStartResult(json("""{"authorizationUrl":"https://auth.example/a","signedInAt":null}""")))
        assertEquals(McpSignInStart(null, "2026-12-01T10:00:00Z"), mcpSignInStartResult(json("""{"authorizationUrl":null,"signedInAt":"2026-12-01T10:00:00Z"}""")))
        assertNull("Neither a page nor a sign-in", mcpSignInStartResult(json("""{"authorizationUrl":null,"signedInAt":null}""")))
        assertNull("Only http(s) pages open", mcpSignInStartResult(json("""{"authorizationUrl":"intent://x"}""")))
        assertNull(mcpSignInStartResult(json("""{"authorizationUrl":"https://a/${"x".repeat(16_384)}"}""")))
        assertNull(mcpSignInStartResult(JsonPrimitive("x")))
        assertEquals("2026-12-01T10:00:00Z", mcpSignInCompleteResult(json("""{"signedInAt":"2026-12-01T10:00:00Z"}""")))
        assertNull(mcpSignInCompleteResult(json("{}")))
        assertEquals("Token expired", mcpSignInRefusal(json("""{"_tag":"ProviderMcpSignInError","server":"linear","detail":"Token expired"}""")))
        assertEquals("Missing scope", mcpSignInRefusal(json("""{"_tag":"EnvironmentAuthorizationError","message":"Missing scope","requiredScope":"providers:manage"}""")))
        assertEquals(300, mcpSignInRefusal(json("""{"_tag":"ProviderMcpSignInError","detail":"${"d".repeat(400)}"}"""))!!.length)
        assertNull(mcpSignInRefusal(json("""{"_tag":"SomethingNew","message":"No"}""")))
        assertFalse(mcpCallbackUrlValid("  "))
        assertFalse(mcpCallbackUrlValid("x".repeat(16_385)))
        assertTrue(mcpCallbackUrlValid("http://127.0.0.1/cb"))
    }

    private class Fixture(permissions: String = """"orchestration:read","orchestration:operate","providers:manage"""", requestTimeoutMillis: Long = 30_000) : AutoCloseable {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = T3Client(scope, requestTimeoutMillis = requestTimeoutMillis, mcpSignInTimeoutMillis = requestTimeoutMillis)
        val server = MockWebServer()
        val calls = CopyOnWriteArrayList<Pair<String, JsonObject>>()
        @Volatile var failure: String = """[{"_tag":"Fail","error":{"_tag":"ProviderMcpSignInError","server":"linear","detail":"The server refused the code"}}]"""
        /** Reply value per tag; null answers with [failure], [SILENT] never answers. */
        @Volatile var reply: (String) -> String? = { tag ->
            if (tag == "provider.mcpSignIn.start") """{"authorizationUrl":"https://auth.example/a","signedInAt":null}""" else """{"signedInAt":"2026-12-01T10:00:00.000Z"}"""
        }
        init {
            val config = """{"providers":[],"environment":{"capabilities":{}},"settings":{}}"""
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when {
                    request.path == "/.well-known/t3/environment" -> json("""{"environmentId":"env","orchestrationProtocolVersion":2}""")
                    request.path == "/api/auth/session" -> json("""{"authenticated":true,"permissions":[$permissions]}""")
                    request.path == "/api/auth/websocket-ticket/rpc" -> json("""{"ticket":"rpc"}""")
                    request.path.orEmpty().startsWith("/ws?") -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val frame = EffectRpc.decode(text).single()
                            if (frame.string("_tag") != "Request") return
                            val id = frame.string("id")
                            when (val tag = frame.string("tag")) {
                                "server.getConfig" -> complete(webSocket, id, config)
                                "subscribeServerConfig" -> chunk(webSocket, id, """{"version":1,"type":"snapshot","config":$config}""")
                                "orchestration.subscribeShell" -> chunk(webSocket, id, """{"kind":"snapshot","snapshot":{"snapshotSequence":10,"projects":[{"id":"p","title":"P","workspaceRoot":"/w"}],"threads":[{"id":"t","projectId":"p","title":"T"}]}},{"kind":"synchronized"}""")
                                "provider.mcpSignIn.start", "provider.mcpSignIn.complete" -> {
                                    calls += tag to frame.obj("payload")
                                    val answer = reply(tag)
                                    if (answer == SILENT) return
                                    answer?.let { complete(webSocket, id, it) }
                                        ?: webSocket.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Failure","cause":$failure}}""")
                                }
                            }
                        }
                    })
                    else -> MockResponse().setResponseCode(404)
                }
            }
            server.start()
        }
        suspend fun connect(ready: (ClientState) -> Boolean = { it.canWriteThreads }) {
            client.connect(SavedEnvironment("env", "Fixture", server.url("/").toString(), "bearer-secret"))
            withTimeout(30_000) { client.state.first(ready) }
        }
        fun calls(tag: String) = calls.filter { it.first == tag }.map { it.second }
        override fun close() { client.close(); scope.cancel(); server.shutdown() }
        companion object {
            const val SILENT = "silent"
            fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
            fun complete(ws: WebSocket, id: String, value: String) { ws.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Success","value":$value}}""") }
            fun chunk(ws: WebSocket, id: String, value: String) { ws.send("""{"_tag":"Chunk","requestId":"$id","values":[$value]}""") }
        }
    }

    @Test fun startThenCompleteAreEachSentOnce() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            withTimeout(30_000) { f.client.state.first { it.canManageProviders } }
            assertEquals(McpSignInStart("https://auth.example/a", null), f.client.startMcpSignIn("env", target))
            assertEquals("2026-12-01T10:00:00.000Z", f.client.completeMcpSignIn("env", target, "http://127.0.0.1:1/cb?code=c"))
            assertEquals(listOf(json("""{"threadId":"t","providerThreadId":"pt","server":"linear"}""")), f.calls("provider.mcpSignIn.start"))
            assertEquals(listOf(json("""{"threadId":"t","providerThreadId":"pt","server":"linear","callbackUrl":"http://127.0.0.1:1/cb?code=c"}""")),
                f.calls("provider.mcpSignIn.complete"))
        }
    }

    @Test fun providersManageAloneIsEnough() = runBlocking<Unit> {
        // T3 authorizes both RPCs with `providers:manage` only; a token without `orchestration:operate` still signs in.
        Fixture(permissions = """"orchestration:read","providers:manage"""").use { f ->
            f.connect { it.canManageProviders && it.shellLive }
            assertFalse(f.client.state.value.canWriteThreads)
            assertEquals(McpSignInStart("https://auth.example/a", null), f.client.startMcpSignIn("env", target))
            assertEquals(1, f.calls("provider.mcpSignIn.start").size)
        }
    }

    @Test fun withoutProvidersManageOrOnAnotherMachineNothingIsSent() = runBlocking<Unit> {
        Fixture(permissions = """"orchestration:read","orchestration:operate"""").use { f ->
            f.connect()
            assertFalse(f.client.state.value.canManageProviders)
            assertTrue(runCatching { f.client.startMcpSignIn("env", target) }.exceptionOrNull() is McpSignInRefused)
            assertTrue(runCatching { f.client.startMcpSignIn("other", target) }.isFailure)
            assertTrue("A blank address is refused locally", runCatching { f.client.completeMcpSignIn("env", target, " ") }.exceptionOrNull() is McpSignInRefused)
            assertTrue(f.calls.isEmpty())
        }
    }

    @Test fun aRefusalShowsTheDetailAndKeepsTheSession() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            withTimeout(30_000) { f.client.state.first { it.canManageProviders } }
            f.reply = { null }
            val error = runCatching { f.client.completeMcpSignIn("env", target, "http://127.0.0.1/cb") }.exceptionOrNull()
            assertTrue("$error", error is McpSignInRefused)
            assertEquals("The server refused the code", error?.message)
            assertEquals(1, f.calls("provider.mcpSignIn.complete").size)
            assertEquals(ConnectionStatus.Connected, f.client.state.value.connection)
        }
    }

    @Test fun unknownFailuresBadRepliesAndSilenceAreUncertainAndNeverResent() = runBlocking<Unit> {
        val cases = listOf<Pair<String?, String>>(
            null to """[{"_tag":"Die","defect":"boom"}]""",
            null to """[{"_tag":"Fail","error":{"_tag":"SomethingNew","message":"No"}}]""",
            """{"authorizationUrl":"javascript:alert(1)"}""" to "",
            Fixture.SILENT to "",
        )
        for ((answer, cause) in cases) Fixture(requestTimeoutMillis = 2_000).use { f ->
            f.connect()
            withTimeout(30_000) { f.client.state.first { it.canManageProviders } }
            if (cause.isNotEmpty()) f.failure = cause
            f.reply = { answer }
            val error = runCatching { f.client.startMcpSignIn("env", target) }.exceptionOrNull()
            assertTrue("$answer $cause: $error", error is UncertainOutcomeException)
            assertEquals(1, f.calls("provider.mcpSignIn.start").size)
            // A silent socket is the stalled-socket probe's to judge (this fixture never answers its Ping).
            if (answer != Fixture.SILENT) assertEquals("An unknown sign-in never fails the session", ConnectionStatus.Connected, f.client.state.value.connection)
        }
    }
}
