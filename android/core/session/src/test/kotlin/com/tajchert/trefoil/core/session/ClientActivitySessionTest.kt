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
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

/** `server.reportClientActivity`: the payload, foreground-only renewals, the release on backgrounding, and rejections. */
class ClientActivitySessionTest {
    private fun json(value: String) = Json.parseToJsonElement(value).jsonObject

    @Test fun payloadMatchesTheMobileReporter() {
        val at = Instant.parse("2026-12-01T10:00:00.123456Z")
        assertEquals(json("""{"environmentId":"env","clientId":"mobile-1","clientKind":"mobile","visible":true,"focused":true,"recentlyInteracted":true,
            "appState":"active","scopes":[{"type":"provider-status"}],"ttlMs":45000,"observedAt":"2026-12-01T10:00:00.123Z"}"""),
            clientActivityPayload("env", "mobile-1", foreground = true, observedAt = at))
        val background = clientActivityPayload(null, "mobile-1", foreground = false, observedAt = at)
        assertNull(background["environmentId"])
        assertEquals(JsonPrimitive(false), background["visible"]); assertEquals(JsonPrimitive("background"), background["appState"])
        assertTrue(clientActivityIdValid("mobile-${"a".repeat(121)}"))
        assertFalse(clientActivityIdValid("mobile-${"a".repeat(122)}"))
        assertFalse(clientActivityIdValid(" mobile-1")); assertFalse(clientActivityIdValid(""))
    }

    private class Fixture(clientActivityId: String? = "mobile-test") : AutoCloseable {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = T3Client(scope, clientActivityId = clientActivityId, clientActivityIntervalMillis = 300)
        val server = MockWebServer()
        val reports = CopyOnWriteArrayList<JsonObject>()
        @Volatile var reject = false
        init {
            val config = """{"providers":[],"environment":{"capabilities":{}},"settings":{}}"""
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when {
                    request.path == "/.well-known/t3/environment" -> json("""{"environmentId":"env","orchestrationProtocolVersion":2}""")
                    request.path == "/api/auth/session" -> json("""{"authenticated":true,"permissions":["orchestration:read","orchestration:operate"]}""")
                    request.path == "/api/auth/websocket-ticket/rpc" -> json("""{"ticket":"rpc"}""")
                    request.path.orEmpty().startsWith("/ws?") -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val frame = EffectRpc.decode(text).single()
                            if (frame.string("_tag") == "Ping") { webSocket.send("""{"_tag":"Pong"}"""); return }
                            if (frame.string("_tag") != "Request") return
                            val id = frame.string("id")
                            when (frame.string("tag")) {
                                "server.getConfig" -> complete(webSocket, id, config)
                                "subscribeServerConfig" -> chunk(webSocket, id, """{"version":1,"type":"snapshot","config":$config}""")
                                "orchestration.subscribeShell" -> chunk(webSocket, id, """{"kind":"snapshot","snapshot":{"snapshotSequence":10,"projects":[],"threads":[]}},{"kind":"synchronized"}""")
                                "server.reportClientActivity" -> {
                                    reports += frame.obj("payload")
                                    if (reject) webSocket.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Failure","cause":[{"_tag":"Die","defect":"Unknown method"}]}}""")
                                    else complete(webSocket, id, "null")
                                }
                                else -> webSocket.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Failure","cause":[{"_tag":"Die","defect":"unsupported"}]}}""")
                            }
                        }
                    })
                    else -> MockResponse().setResponseCode(404)
                }
            }
            server.start()
        }
        suspend fun connect() {
            client.connect(SavedEnvironment("env", "Fixture", server.url("/").toString(), "bearer-secret"))
            withTimeout(30_000) { client.state.first { it.connection == ConnectionStatus.Connected } }
        }
        suspend fun awaitReports(count: Int) = withTimeout(30_000) { while (reports.size < count) delay(20) }
        override fun close() { client.close(); scope.cancel(); server.shutdown() }
        companion object {
            fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
            fun complete(ws: WebSocket, id: String, value: String) { ws.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Success","value":$value}}""") }
            fun chunk(ws: WebSocket, id: String, value: String) { ws.send("""{"_tag":"Chunk","requestId":"$id","values":[$value]}""") }
        }
    }

    @Test fun aForegroundAppRenewsItsLeaseAndReleasesItOnceWhenBackgrounded() = runBlocking<Unit> {
        Fixture().use { f ->
            f.client.setAppForeground(true)
            f.connect()
            f.awaitReports(3)
            assertTrue(f.reports.all { it["visible"] == JsonPrimitive(true) && it["clientId"] == JsonPrimitive("mobile-test") && it["environmentId"] == JsonPrimitive("env") })
            f.client.setAppForeground(false)
            withTimeout(30_000) { while (f.reports.last()["visible"] != JsonPrimitive(false)) delay(20) }
            val released = f.reports.size
            delay(1_000)
            assertEquals("A background app reports once, then stops", released, f.reports.size)
            assertEquals(JsonPrimitive("background"), f.reports.last()["appState"])
            f.client.setAppForeground(true)
            f.awaitReports(released + 1)
            assertEquals(JsonPrimitive(true), f.reports.last()["visible"])
        }
    }

    @Test fun aBackgroundConnectOrAClientWithoutAnIdReportsNothing() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            delay(800)
            assertTrue("Never foregrounded: nothing to report or release", f.reports.isEmpty())
        }
        Fixture(clientActivityId = null).use { f ->
            f.client.setAppForeground(true)
            f.connect()
            delay(800)
            assertTrue(f.reports.isEmpty())
        }
    }

    @Test fun aRejectionStopsReportsForThatConnectionWithoutFailingIt() = runBlocking<Unit> {
        Fixture().use { f ->
            f.reject = true
            f.client.setAppForeground(true)
            f.connect()
            f.awaitReports(1)
            delay(1_000)
            assertEquals("Never retried on this connection", 1, f.reports.size)
            f.client.setAppForeground(false); f.client.setAppForeground(true)
            delay(600)
            assertEquals(1, f.reports.size)
            assertEquals(ConnectionStatus.Connected, f.client.state.value.connection)
            assertNull(f.client.state.value.error)
        }
    }
}
