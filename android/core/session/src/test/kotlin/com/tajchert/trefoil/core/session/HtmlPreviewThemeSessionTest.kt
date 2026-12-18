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
import org.junit.Test

/** `subscribeHtmlPreviewTheme`: newer than the pinned protocol, optional, gated on `capabilities.htmlPreviewTheme`. */
class HtmlPreviewThemeSessionTest {
    private data class Request(val ws: WebSocket, val id: String, val payload: JsonObject)

    private class Fixture(private val capabilities: String) : AutoCloseable {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = T3Client(scope)
        val server = MockWebServer()
        val themes = Channel<Request>(Channel.UNLIMITED)
        val interrupts = Channel<String>(Channel.UNLIMITED)
        init {
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when {
                    request.path == "/.well-known/t3/environment" -> json("""{"environmentId":"env","orchestrationProtocolVersion":2}""")
                    request.path == "/api/auth/session" -> json("""{"authenticated":true,"permissions":["orchestration:read","orchestration:operate"]}""")
                    request.path == "/api/auth/websocket-ticket/rpc" -> json("""{"ticket":"rpc"}""")
                    request.path.orEmpty().startsWith("/ws?") -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val frame = EffectRpc.decode(text).single()
                            if (frame.string("_tag") == "Interrupt") { interrupts.trySend(frame.string("requestId")); return }
                            if (frame.string("_tag") != "Request") return
                            val id = frame.string("id")
                            when (frame.string("tag")) {
                                "server.getConfig" -> complete(webSocket, id, """{"providers":[],"environment":{"capabilities":$capabilities},"settings":{}}""")
                                "subscribeServerConfig" -> chunk(webSocket, id, """{"version":1,"type":"snapshot","config":{"providers":[],"environment":{"capabilities":$capabilities},"settings":{}}}""")
                                "orchestration.subscribeShell" -> chunk(webSocket, id, """{"kind":"snapshot","snapshot":{"snapshotSequence":10,"projects":[{"id":"p","title":"P","workspaceRoot":"/w"}],"threads":[{"id":"t1","projectId":"p","title":"One"},{"id":"t2","projectId":"p","title":"Two"}]}},{"kind":"synchronized"}""")
                                "orchestration.subscribeThread" -> {
                                    val threadId = frame.obj("payload").string("threadId")
                                    chunk(webSocket, id, """{"kind":"snapshot","projection":{"thread":{"id":"$threadId"},"messages":[],"runs":[],"turnItems":[],"runtimeRequests":[]}},{"kind":"synchronized"}""")
                                }
                                "subscribeHtmlPreviewTheme" -> themes.trySend(Request(webSocket, id, frame.obj("payload")))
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
            withTimeout(30_000) { client.state.first { it.canWriteThreads } }
        }
        suspend fun open(threadId: String) {
            client.selectThread(threadId)
            withTimeout(30_000) { client.state.first { it.selectedThreadId == threadId && it.canWrite } }
        }
        suspend fun nextStream(): Request = withTimeout(30_000) { themes.receive() }
        suspend fun interrupted(id: String) = withTimeout(30_000) { while (interrupts.receive() != id) {} }
        suspend fun assertNoStream() { delay(150); assertTrue("no stream", themes.tryReceive().isFailure) }
        override fun close() { client.close(); scope.cancel(); server.shutdown() }
        companion object {
            fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
            fun complete(ws: WebSocket, id: String, value: String) { ws.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Success","value":$value}}""") }
            fun chunk(ws: WebSocket, id: String, value: String) { ws.send("""{"_tag":"Chunk","requestId":"$id","values":[$value]}""") }
        }
    }

    private val dark = HtmlPreviewTheme("dark", mapOf("--background" to "#0b0b0c", "--foreground" to "#fafafa"))
    private val light = HtmlPreviewTheme("light", mapOf("--background" to "#ffffff", "--foreground" to "#111111"))
    private fun payload(threadId: String, theme: HtmlPreviewTheme) = buildJsonObject {
        put("threadId", threadId)
        put("theme", buildJsonObject { put("appearance", theme.appearance); put("colors", buildJsonObject { theme.colors.forEach { (k, v) -> put(k, v) } }) })
    }

    @Test fun withoutTheCapabilityNothingIsSubscribed() = runBlocking<Unit> {
        for (capabilities in listOf("{}", """{"htmlPreviewTheme":false}""", """{"htmlPreviewTheme":"true"}""", """{"htmlPreviewTheme":1}""")) {
            Fixture(capabilities).use { f ->
                f.client.setHtmlPreviewTheme(dark); f.client.setThreadViewing(true)
                f.connect(); f.open("t1")
                f.assertNoStream()
                assertEquals(capabilities, ConnectionStatus.Connected, f.client.state.value.connection)
                assertNull(capabilities, f.client.state.value.error)
            }
        }
    }

    @Test fun waitsForAThemeAndForTheConversationToBeOnScreen() = runBlocking<Unit> {
        Fixture("""{"htmlPreviewTheme":true}""").use { f ->
            f.connect(); f.open("t1")
            f.client.setThreadViewing(true)
            f.assertNoStream()
            f.client.setThreadViewing(false)
            f.client.setHtmlPreviewTheme(dark)
            f.assertNoStream()
            f.client.setThreadViewing(true)
            val stream = f.nextStream()
            assertEquals(payload("t1", dark), stream.payload)
            // The same theme again keeps the stream; leaving the screen interrupts it.
            f.client.setHtmlPreviewTheme(dark); f.client.setThreadViewing(true)
            f.assertNoStream()
            f.client.setThreadViewing(false)
            f.interrupted(stream.id)
        }
    }

    @Test fun threadSwitchAndThemeChangeReplaceTheStream() = runBlocking<Unit> {
        Fixture("""{"htmlPreviewTheme":true}""").use { f ->
            f.client.setHtmlPreviewTheme(dark); f.client.setThreadViewing(true)
            f.connect(); f.open("t1")
            val first = f.nextStream()
            assertEquals(payload("t1", dark), first.payload)
            f.client.selectThread("t2")
            f.interrupted(first.id)
            val second = f.nextStream()
            assertEquals(payload("t2", dark), second.payload)
            f.client.setHtmlPreviewTheme(light)
            f.interrupted(second.id)
            assertEquals(payload("t2", light), f.nextStream().payload)
        }
    }

    @Test fun disconnectEndsTheStreamAndReconnectStartsAnother() = runBlocking<Unit> {
        Fixture("""{"htmlPreviewTheme":true}""").use { f ->
            f.client.setHtmlPreviewTheme(dark); f.client.setThreadViewing(true)
            f.connect(); f.open("t1")
            f.nextStream()
            f.client.disconnect()
            f.assertNoStream()
            f.connect()
            withTimeout(30_000) { f.client.state.first { it.selectedThreadId == "t1" && it.canWrite } }
            assertEquals(payload("t1", dark), f.nextStream().payload)
        }
    }

    @Test fun streamFailureIsSilentAndNotRetried() = runBlocking<Unit> {
        Fixture("""{"htmlPreviewTheme":true}""").use { f ->
            f.client.setHtmlPreviewTheme(dark); f.client.setThreadViewing(true)
            f.connect(); f.open("t1")
            val stream = f.nextStream()
            stream.ws.send("""{"_tag":"Exit","requestId":"${stream.id}","exit":{"_tag":"Failure","cause":[{"_tag":"Die","defect":"Unknown request tag"}]}}""")
            f.assertNoStream()
            // Unrelated syncs do not restart it for the same thread and theme.
            f.client.setThreadViewing(true); f.client.setHtmlPreviewTheme(dark)
            f.assertNoStream()
            val state = f.client.state.value
            assertEquals(ConnectionStatus.Connected, state.connection); assertNull(state.error); assertTrue(state.canWrite)
            // A new theme is a new request.
            f.client.setHtmlPreviewTheme(light)
            assertEquals(payload("t1", light), f.nextStream().payload)
        }
    }

    @Test fun decodesCapabilityAndPayload() {
        fun obj(text: String) = Json.parseToJsonElement(text).jsonObject
        assertTrue(htmlPreviewThemeCapability(obj("""{"environment":{"capabilities":{"htmlPreviewTheme":true}}}""")))
        assertFalse(htmlPreviewThemeCapability(obj("{}")))
        assertFalse(htmlPreviewThemeCapability(obj("""{"environment":{"capabilities":{"htmlPreviewTheme":"true"}}}""")))
        assertEquals(payload("t", dark), htmlPreviewThemePayload("t", dark))
    }
}
