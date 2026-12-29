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
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** Agent (provider) updates: advisories and update states on provider instances, and the send-once `server.updateProvider`. */
class ProviderUpdateSessionTest {
    private fun json(value: String) = Json.parseToJsonElement(value).jsonObject
    private fun fixture(name: String): String {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "protocol/fixtures/$name").isFile) dir = dir.parentFile
        return File(dir ?: error("Fixture $name not found"), "protocol/fixtures/$name").readText()
    }

    @Test fun advisoriesAndUpdateStatesAreReadLeniently() {
        val providers = json(fixture("server-providers-advisory.json")).obj("payload").objects("providers")
        val (codex, claude, cursor) = providerInstances(providers)
        assertEquals(ProviderVersionAdvisory("behind_latest", "0.79.0", "0.80.0", "npm install -g @openai/codex@latest", canUpdate = true,
            canInstallVersion = true, checkedAt = "2026-12-18T18:00:00.000Z", message = "Codex 0.80.0 is available."), codex.versionAdvisory)
        assertTrue(codex.versionAdvisory!!.isBehind)
        assertEquals(ProviderUpdateState("running", startedAt = "2026-12-18T18:04:10.000Z", message = "Installing Codex 0.80.0."), codex.updateState)
        assertTrue(codex.updateState!!.isActive)
        assertFalse("A missing canUpdate is false (T3 decoding default)", claude.versionAdvisory!!.canUpdate)
        assertFalse(claude.versionAdvisory!!.canInstallVersion)
        assertNull(claude.updateState)
        assertNull("An unknown advisory status reads as absent", cursor.versionAdvisory)
        assertEquals(ProviderUpdateState("idle"), cursor.updateState)
        assertFalse(cursor.updateState!!.isActive)

        assertNull(providerVersionAdvisory(JsonPrimitive("behind_latest")))
        assertTrue(providerVersionAdvisory(json("""{"status":"unknown","checkFailed":true}"""))!!.checkFailed)
        assertFalse(providerVersionAdvisory(json("""{"status":"unknown"}"""))!!.checkFailed)
        assertNull(providerVersionAdvisory(json("""{"currentVersion":"1.0.0"}""")))
        assertNull(providerUpdateState(json("""{"status":"exploded"}""")))
        assertEquals("unchanged", providerUpdateState(json("""{"status":"unchanged"}"""))?.status)
        val long = providerUpdateState(json("""{"status":"failed","output":"${"x".repeat(12_000)}"}"""))!!
        assertEquals(10_000, long.output!!.length)
        assertNull(providerUpdateState(json("""{"status":"failed","output":"  "}"""))!!.output)
    }

    @Test fun theLatestVersionCompatibilityIsRead() {
        val parsed = providerInstances(listOf(
            json("""{"instanceId":"a","driver":"codex","compatibilityAdvisory":{"status":"graceful","latestVersionStatus":"broken"}}"""),
            json("""{"instanceId":"b","driver":"codex","compatibilityAdvisory":{"status":"ok"}}"""),
            json("""{"instanceId":"c","driver":"codex","compatibilityAdvisory":"nope"}"""),
            json("""{"instanceId":"d","driver":"codex"}"""),
        ))
        assertEquals(listOf("broken", null, null, null), parsed.map { it.latestVersionCompatibility })
    }

    @Test fun wireShapesMatchTheFixtures() {
        val wire = json(fixture("server-provider-update.json"))
        assertEquals(wire.obj("request").obj("payload"), providerUpdatePayload("codex", "codex", null))
        assertEquals(json("""{"provider":"codex","instanceId":"codex-work","targetVersion":"0.80.0"}"""), providerUpdatePayload("codex", "codex-work", " 0.80.0 "))
        assertEquals(ProviderUpdateOutcome.Updated, providerUpdateOutcome(wire["success"], "codex"))
        assertEquals(ProviderUpdateOutcome.Failed("npm exited with code 243."), providerUpdateOutcome(wire["failedSuccess"], "codex"))
        assertEquals("Another instance's success is not this one's",
            ProviderUpdateOutcome.Failed(PROVIDER_UPDATE_DID_NOT_FINISH), providerUpdateOutcome(wire["success"], "codex-work"))
        assertNull(providerUpdateOutcome(JsonNull, "codex"))
        val refusal = exitFailError(wire.obj("refusal"))
        assertEquals("This provider does not support one-click updates.", providerUpdateRefusal(refusal))
        assertEquals("Not allowed", providerUpdateRefusal(json("""{"_tag":"EnvironmentAuthorizationError","message":"Not allowed"}""")))
        assertNull(providerUpdateRefusal(json("""{"_tag":"SomethingElse","reason":"x"}""")))
    }

    private class Fixture(
        permissions: String = """"orchestration:read","orchestration:operate","providers:manage"""",
        codexState: String = """{"status":"idle","startedAt":null,"finishedAt":null,"message":null,"output":null}""",
        requestTimeoutMillis: Long = 30_000,
        serverUpdateTimeoutMillis: Long = 30_000,
    ) : AutoCloseable {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val server = MockWebServer()
        val client: T3Client
        val calls = CopyOnWriteArrayList<JsonObject>()
        val updateIds = CopyOnWriteArrayList<String>()
        val interrupts = CopyOnWriteArrayList<String>()
        @Volatile var socket: WebSocket? = null
        @Volatile var configId: String? = null
        @Volatile var onUpdate: (WebSocket, String) -> Unit = { ws, id -> complete(ws, id, reply("succeeded", "Updated to 0.80.0.")) }
        init {
            val config = """{"providers":[${provider("codex", codexState)},${provider("claudeAgent", null)}],"environment":{"environmentId":"env","serverVersion":"0.37.0","capabilities":{}},"settings":{}}"""
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when {
                    request.path == "/.well-known/t3/environment" -> json("""{"environmentId":"env","orchestrationProtocolVersion":2}""")
                    request.path == "/api/auth/session" -> json("""{"authenticated":true,"permissions":[$permissions]}""")
                    request.path == "/api/auth/websocket-ticket/rpc" -> json("""{"ticket":"rpc"}""")
                    request.path.orEmpty().startsWith("/ws?") -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) { socket = webSocket }
                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val frame = EffectRpc.decode(text).single()
                            if (frame.string("_tag") == "Ping") { webSocket.send("""{"_tag":"Pong"}"""); return }
                            if (frame.string("_tag") == "Interrupt") { interrupts += frame.string("requestId"); return }
                            if (frame.string("_tag") != "Request") return
                            val id = frame.string("id")
                            when (frame.string("tag")) {
                                "server.getConfig" -> complete(webSocket, id, config)
                                "subscribeServerConfig" -> { configId = id; chunk(webSocket, id, """{"version":1,"type":"snapshot","config":$config}""") }
                                "orchestration.subscribeShell" -> chunk(webSocket, id, """{"kind":"snapshot","snapshot":{"snapshotSequence":10,"projects":[],"threads":[]}},{"kind":"synchronized"}""")
                                "server.updateProvider" -> { calls += frame.obj("payload"); updateIds += id; onUpdate(webSocket, id) }
                            }
                        }
                    })
                    else -> MockResponse().setResponseCode(404)
                }
            }
            server.start()
            client = T3Client(scope, requestTimeoutMillis = requestTimeoutMillis, serverUpdateTimeoutMillis = serverUpdateTimeoutMillis)
        }
        suspend fun connect() {
            client.connect(SavedEnvironment("env", "Fixture", server.url("/").toString(), "bearer-secret"))
            withTimeout(30_000) { client.state.first { it.shellLive && it.providers.isNotEmpty() } }
        }
        /** Pushes a provider status event on the config stream, as the server does while it installs. */
        fun pushCodexState(state: String) {
            val ws = socket ?: error("Not connected"); val id = configId ?: error("No config stream")
            chunk(ws, id, """{"version":1,"type":"providerStatuses","payload":{"providers":[${provider("codex", state)},${provider("claudeAgent", null)}]}}""")
        }
        fun updateInterrupted() = interrupts.any { it in updateIds }
        override fun close() { client.close(); scope.cancel(); server.shutdown() }
        companion object {
            fun provider(instanceId: String, updateState: String?) =
                """{"instanceId":"$instanceId","driver":"$instanceId","enabled":true,"status":"ready","checkedAt":"2026-12-18T18:00:00.000Z","models":[],""" +
                    """"versionAdvisory":{"status":"behind_latest","currentVersion":"0.79.0","latestVersion":"0.80.0","updateCommand":"npm install -g x","canUpdate":true,"checkedAt":null,"message":null}""" +
                    (updateState?.let { ""","updateState":$it""" } ?: "") + "}"
            fun reply(status: String, message: String) =
                """{"providers":[${provider("codex", """{"status":"$status","startedAt":null,"finishedAt":null,"message":"$message","output":"secret-ish output"}""")},${provider("claudeAgent", null)}]}"""
            fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
            fun complete(ws: WebSocket, id: String, value: String) { ws.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Success","value":$value}}""") }
            fun chunk(ws: WebSocket, id: String, value: String) { ws.send("""{"_tag":"Chunk","requestId":"$id","values":[$value]}""") }
            fun fail(ws: WebSocket, id: String, error: String) { ws.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Failure","cause":[{"_tag":"Fail","error":$error}]}}""") }
        }
    }

    private suspend fun Fixture.update() = client.updateProvider("env", "codex", "codex")

    @Test fun providerInstancesCarryTheAdvisoryAndFollowTheConfigStream() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            val codex = f.client.state.value.providers.first { it.instanceId == "codex" }
            assertTrue(codex.versionAdvisory!!.isBehind)
            assertEquals("idle", codex.updateState?.status)
            f.pushCodexState("""{"status":"running","startedAt":"2026-12-18T18:04:10.000Z","finishedAt":null,"message":"Installing.","output":null}""")
            val running = withTimeout(10_000) { f.client.state.first { s -> s.providers.any { it.instanceId == "codex" && it.updateState?.isActive == true } } }
            assertEquals("Installing.", running.providers.first { it.instanceId == "codex" }.updateState?.message)
        }
    }

    @Test fun aSucceededUpdateIsSentOnceWithTheInstance() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            f.update()
            assertEquals(listOf(json("""{"provider":"codex","instanceId":"codex"}""")), f.calls)
            assertEquals(ConnectionStatus.Connected, f.client.state.value.connection)
        }
    }

    @Test fun aFailedInstallReportsTheServersMessage() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            f.onUpdate = { ws, id -> Fixture.complete(ws, id, Fixture.reply("failed", "npm exited with code 243.")) }
            val error = runCatching { f.update() }.exceptionOrNull()
            assertTrue("$error", error is ServerUpdateException)
            assertEquals("npm exited with code 243.", error?.message)
            assertEquals(1, f.calls.size)
            assertEquals(ConnectionStatus.Connected, f.client.state.value.connection)
        }
    }

    @Test fun aRefusalCarriesTheReasonAndKeepsTheSession() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            f.onUpdate = { ws, id -> Fixture.fail(ws, id, """{"_tag":"ServerProviderUpdateError","provider":"codex","reason":"An update is already running for this provider."}""") }
            val error = runCatching { f.update() }.exceptionOrNull()
            assertTrue("$error", error is ServerUpdateException)
            assertEquals("An update is already running for this provider.", error?.message)
            assertEquals(ConnectionStatus.Connected, f.client.state.value.connection)
            f.onUpdate = { ws, id -> Fixture.fail(ws, id, """{"_tag":"EnvironmentAuthorizationError","message":"providers:manage is required."}""") }
            assertEquals("providers:manage is required.", runCatching { f.update() }.exceptionOrNull()?.message)
        }
    }

    @Test fun socketLossAfterSendIsUnknownAndNeverResent() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            f.onUpdate = { ws, _ -> ws.cancel() }
            val error = runCatching { f.update() }.exceptionOrNull()
            assertTrue("$error", error is UncertainOutcomeException)
            f.connect()
            delay(200)
            assertEquals("Reconnecting never replays the update", 1, f.calls.size)
        }
    }

    @Test fun aSilentInstallTimesOutWithoutInterruptingIt() = runBlocking<Unit> {
        Fixture(serverUpdateTimeoutMillis = 500).use { f ->
            f.connect()
            f.onUpdate = { _, _ -> }
            assertTrue(runCatching { f.update() }.exceptionOrNull() is UncertainOutcomeException)
            delay(200)
            assertFalse("The install is never interrupted", f.updateInterrupted())
            assertEquals(ConnectionStatus.Connected, f.client.state.value.connection)
        }
    }

    @Test fun nothingIsSentWithoutPermissionWhileBusyOrDisconnected() = runBlocking<Unit> {
        Fixture(permissions = """"orchestration:read","orchestration:operate","environment:maintain"""").use { f ->
            f.connect()
            assertFalse(f.client.state.value.canManageProviders)
            assertTrue("environment:maintain is not providers:manage", runCatching { f.update() }.exceptionOrNull() is ServerUpdateException)
            assertTrue(f.calls.isEmpty())
        }
        Fixture(codexState = """{"status":"queued","startedAt":null,"finishedAt":null,"message":"Waiting.","output":null}""").use { f ->
            f.connect()
            assertEquals("An update is already running for this provider.", runCatching { f.update() }.exceptionOrNull()?.message)
            assertTrue(f.calls.isEmpty())
        }
        Fixture().use { f ->
            f.connect()
            assertTrue("Another machine", runCatching { f.client.updateProvider("other", "codex", "codex") }.exceptionOrNull() is ServerUpdateException)
            assertTrue("Unknown instance", runCatching { f.client.updateProvider("env", "codex", "codex-work") }.exceptionOrNull() is ServerUpdateException)
            assertTrue("Driver mismatch", runCatching { f.client.updateProvider("env", "claudeAgent", "codex") }.exceptionOrNull() is ServerUpdateException)
            f.client.disconnect()
            assertEquals(PROVIDER_UPDATE_NOT_SENT, runCatching { f.update() }.exceptionOrNull()?.message)
            assertTrue(f.calls.isEmpty())
        }
    }
}
