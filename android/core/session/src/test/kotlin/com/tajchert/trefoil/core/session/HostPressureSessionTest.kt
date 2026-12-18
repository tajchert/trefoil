package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.mockwebserver.*
import okhttp3.mockwebserver.Dispatcher
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

class HostPressureSessionTest {
    @get:Rule val timeout: Timeout = Timeout.seconds(120)

    private class Fixture(private val afterSnapshot: String = "", private val snapshotExtra: String = "") : AutoCloseable {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = T3Client(scope)
        val server = MockWebServer()
        val configPayloads = Channel<JsonObject>(Channel.UNLIMITED)
        val configStream = Channel<Pair<WebSocket, String>>(Channel.UNLIMITED)
        val acks = Channel<String>(Channel.UNLIMITED)
        private val streams = java.util.concurrent.ConcurrentHashMap<String, WebSocket>()
        init {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when {
                    request.path == "/.well-known/t3/environment" -> json("""{"environmentId":"env","orchestrationProtocolVersion":2}""")
                    request.path == "/api/auth/session" -> json("""{"authenticated":true,"permissions":["orchestration:read","orchestration:operate"]}""")
                    request.path == "/api/auth/websocket-ticket/rpc" -> json("""{"ticket":"rpc"}""")
                    request.path.orEmpty().startsWith("/ws?") -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val frame = EffectRpc.decode(text).single()
                            if (frame.string("_tag") == "Ack") { val acked = frame.string("requestId"); streams.remove(acked)?.let { configStream.trySend(it to acked) } ?: acks.trySend(acked); return }
                            if (frame.string("_tag") != "Request") return
                            val id = frame.string("id")
                            when (frame.string("tag")) {
                                "subscribeServerConfig" -> {
                                    configPayloads.trySend(frame.obj("payload")); streams[id] = webSocket
                                    chunk(webSocket, id, """{"version":1,"type":"snapshot","config":{"providers":[]$snapshotExtra}}$afterSnapshot""")
                                }
                                "orchestration.subscribeShell" -> chunk(webSocket, id, """{"kind":"snapshot","snapshot":{"projects":[],"threads":[]}},{"kind":"synchronized"}""")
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
        override fun close() { client.close(); scope.cancel(); server.shutdown() }
        companion object {
            fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
            fun chunk(ws: WebSocket, id: String, value: String) { ws.send("""{"_tag":"Chunk","requestId":"$id","values":[$value]}""") }
        }
    }

    private val calm = """{"memory":"none","cpu":"none","io":"none","disk":"none","diskFreeBytes":null,"heaviestAgents":[]}"""
    private fun severeMemory(since: Long) = """{"memory":"severe","cpu":"none","io":"none","disk":"none","diskFreeBytes":null,
        "heaviestAgents":[{"threadId":"t1","agent":"claude","memoryBytes":1048576,"cpuCores":null}],"severeSince":{"memory":$since}}""".replace("\n", "")

    @Test fun subscribesWithTheOptInsAndFollowsLivePressureUntilTheConnectionEnds() = runBlocking {
        Fixture().use { f ->
            f.connect()
            val payload = withTimeout(30_000) { f.configPayloads.receive() }
            assertEquals(JsonPrimitive(true), payload["omitKeybindings"]); assertEquals(JsonPrimitive(true), payload["hostPressure"])
            assertNull("Nothing arrived yet", f.client.state.value.hostPressure)
            val (ws, id) = withTimeout(30_000) { f.configStream.receive() }
            suspend fun event(json: String) { Fixture.chunk(ws, id, json); withTimeout(30_000) { while (f.acks.receive() != id) {} } }
            event("""{"version":1,"type":"hostPressureUpdated","payload":${severeMemory(100)}}""")
            val pressure = f.client.state.value.hostPressure!!
            assertEquals(listOf(HostPressureKind.Memory), pressure.severeKinds); assertEquals("t1", pressure.culprit("t1")?.threadId)
            // A malformed payload says nothing; a later settings snapshot without it keeps the sample.
            event("""{"version":1,"type":"hostPressureUpdated","payload":{"broken":true}}""")
            event("""{"version":1,"type":"snapshot","config":{"providers":[]}}""")
            assertEquals(pressure, f.client.state.value.hostPressure)
            event("""{"version":1,"type":"hostPressureUpdated","payload":$calm}""")
            assertEquals(emptyList<HostPressureKind>(), f.client.state.value.hostPressure!!.severeKinds)
            event("""{"version":1,"type":"hostPressureUpdated","payload":${severeMemory(200)}}""")
            assertNotNull(f.client.state.value.hostPressure)
            // Live state only: gone with the connection, never restored from the per-environment cache.
            f.client.disconnect()
            assertNull(f.client.state.value.hostPressure)
        }
    }

    @Test fun anEventSentWithTheFirstSnapshotIsAppliedOnceTheConfigIsPublished() = runBlocking {
        Fixture(afterSnapshot = """,{"version":1,"type":"hostPressureUpdated","payload":${severeMemoryEarly()}}""").use { f ->
            f.connect()
            withTimeout(30_000) { f.client.state.first { it.hostPressure != null } }
            assertEquals(listOf(HostPressureKind.Memory), f.client.state.value.hostPressure!!.severeKinds)
            f.client.disconnect()
            assertNull(f.client.state.value.hostPressure)
        }
    }

    @Test fun pressureCarriedByTheFirstSnapshotIsApplied() = runBlocking {
        Fixture(snapshotExtra = ""","hostPressure":${severeMemory(400)}""").use { f ->
            f.connect()
            assertEquals(listOf(HostPressureKind.Memory), f.client.state.value.hostPressure!!.severeKinds)
            f.client.disconnect()
            assertNull(f.client.state.value.hostPressure)
        }
    }

    @Test fun aServerThatSendsNoPressureLeavesItAbsent() = runBlocking {
        Fixture().use { f ->
            f.connect()
            val (ws, id) = withTimeout(30_000) { f.configStream.receive() }
            Fixture.chunk(ws, id, """{"version":1,"type":"future.additive","payload":{}}"""); withTimeout(30_000) { while (f.acks.receive() != id) {} }
            assertNull(f.client.state.value.hostPressure)
        }
    }

    private fun severeMemoryEarly() = severeMemory(300)
}
