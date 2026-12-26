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

class CommandOutputSessionTest {
    private data class Request(val ws: WebSocket, val id: String, val payload: JsonObject)

    private class Fixture(private val capabilities: String = """{"commandOutputStreaming":true}""", maxFrameChars: Int? = null) : AutoCloseable {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = if (maxFrameChars == null) T3Client(scope) else T3Client(scope, maxFrameChars = maxFrameChars)
        val server = MockWebServer()
        val outputs = Channel<Request>(Channel.UNLIMITED)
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
                                "server.getConfig" -> webSocket.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Success","value":${config()}}}""")
                                "subscribeServerConfig" -> chunk(webSocket, id, """{"version":1,"type":"snapshot","config":${config()}}""")
                                "orchestration.subscribeShell" -> chunk(webSocket, id, """{"kind":"snapshot","snapshot":{"snapshotSequence":10,"projects":[{"id":"p","title":"P","workspaceRoot":"/w"}],"threads":[{"id":"t1","projectId":"p","title":"One"},{"id":"t2","projectId":"p","title":"Two"}]}},{"kind":"synchronized"}""")
                                "orchestration.subscribeThread" -> {
                                    val threadId = frame.obj("payload").string("threadId")
                                    chunk(webSocket, id, """{"kind":"snapshot","projection":{"thread":{"id":"$threadId"},"messages":[],"runs":[],"turnItems":[],"runtimeRequests":[]}},{"kind":"synchronized"}""")
                                }
                                "orchestration.subscribeCommandOutput" -> outputs.trySend(Request(webSocket, id, frame.obj("payload")))
                            }
                        }
                    })
                    else -> MockResponse().setResponseCode(404)
                }
            }
            server.start()
        }
        private fun config() = """{"providers":[],"environment":{"capabilities":$capabilities},"settings":{}}"""
        suspend fun connect() {
            client.connect(SavedEnvironment("env", "Fixture", server.url("/").toString(), "bearer-secret"))
            withTimeout(30_000) { client.state.first { it.canWriteThreads } }
        }
        suspend fun open(threadId: String) {
            client.selectThread(threadId)
            withTimeout(30_000) { client.state.first { it.selectedThreadId == threadId && it.canWrite } }
        }
        /** Collects [target] into the returned channel, which closes when the flow completes. */
        fun collect(target: CommandOutputTarget = this.target): Pair<Job, Channel<CommandOutput>> {
            val views = Channel<CommandOutput>(Channel.UNLIMITED)
            return scope.launch { client.commandOutput(target).collect { views.send(it) }; views.close() } to views
        }
        val target = CommandOutputTarget("env", "t1", "source", "cmd")
        suspend fun next(): Request = withTimeout(30_000) { outputs.receive() }
        suspend fun awaitInterrupt(id: String) = withTimeout(30_000) { while (interrupts.receive() != id) {} }
        override fun close() { client.close(); scope.cancel(); server.shutdown() }
        companion object {
            fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
            fun chunk(ws: WebSocket, id: String, value: String) { ws.send("""{"_tag":"Chunk","requestId":"$id","values":[$value]}""") }
        }
    }
    private suspend fun Channel<CommandOutput>.next(): CommandOutput = withTimeout(30_000) { receive() }

    @Test fun onlyALiteralCapabilitySubscribes() = runBlocking<Unit> {
        for (capabilities in listOf("{}", """{"commandOutputStreaming":false}""", """{"commandOutputStreaming":"true"}""")) Fixture(capabilities).use { f ->
            f.connect(); f.open("t1")
            assertFalse(f.client.state.value.commandOutputStreamingSupported)
            f.collect()
            delay(150)
            assertTrue(capabilities, f.outputs.tryReceive().isFailure)
        }
    }

    @Test fun framesFoldUntilTheCommandEnds() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect(); f.open("t1")
            val (_, views) = f.collect()
            val stream = f.next()
            assertEquals(buildJsonObject { put("threadId", "source"); put("itemId", "cmd") }, stream.payload)
            Fixture.chunk(stream.ws, stream.id, """{"kind":"replace","text":"10%","truncated":false,"running":true,"extra":1}""")
            assertEquals(CommandOutput("10%"), views.next())
            // A frame of a kind this client does not know, or without text, is skipped.
            Fixture.chunk(stream.ws, stream.id, """{"kind":"later","text":"x","running":true},{"kind":"append","running":true},7""")
            Fixture.chunk(stream.ws, stream.id, """{"kind":"append","text":"\r20%","truncated":false,"running":true}""")
            assertEquals(CommandOutput("20%"), views.next())
            Fixture.chunk(stream.ws, stream.id, """{"kind":"replace","text":"done","truncated":true,"running":false,"savedOutputPath":null}""")
            assertEquals(CommandOutput("done", tailCut = true, running = false, outputTruncated = true), views.next())
            assertTrue("the flow completes with the command", withTimeout(30_000) { views.receiveCatching() }.isClosed)
            assertEquals(ConnectionStatus.Connected, f.client.state.value.connection)
        }
    }

    @Test fun cancellingAndSwitchingThreadsUnsubscribe() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect(); f.open("t1")
            val (collapsed, _) = f.collect()
            val first = f.next()
            collapsed.cancel()
            f.awaitInterrupt(first.id)

            val (_, views) = f.collect()
            val second = f.next()
            f.client.selectThread("t2")
            f.awaitInterrupt(second.id)
            // A late frame of the closed conversation goes nowhere, and the other thread opens no stream.
            Fixture.chunk(second.ws, second.id, """{"kind":"replace","text":"late","truncated":false,"running":true}""")
            delay(150)
            assertTrue(views.tryReceive().isFailure)
            assertTrue(f.outputs.tryReceive().isFailure)
            assertEquals(ConnectionStatus.Connected, f.client.state.value.connection)
        }
    }

    @Test fun anotherEnvironmentsRowNeverSubscribes() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect(); f.open("t1")
            f.collect(f.target.copy(environmentId = "other"))
            f.collect(f.target.copy(viewedThreadId = "t2"))
            delay(150)
            assertTrue(f.outputs.tryReceive().isFailure)
        }
    }

    @Test fun rejectionEndsOnlyTheRow() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect(); f.open("t1")
            val (_, views) = f.collect()
            val stream = f.next()
            stream.ws.send("""{"_tag":"Exit","requestId":"${stream.id}","exit":{"_tag":"Failure","cause":[{"_tag":"Fail","error":{"_tag":"OrchestrationV2CommandOutputError","threadId":"source","message":"No such command."}}]}}""")
            val (_, again) = f.collect(f.target.copy(itemId = "other"))
            val other = f.next()
            other.ws.send("""{"_tag":"Exit","requestId":"${other.id}","exit":{"_tag":"Failure","cause":[{"_tag":"Die","defect":"boom"}]}}""")
            delay(200)
            assertTrue(views.tryReceive().isFailure); assertTrue(again.tryReceive().isFailure)
            assertTrue("not retried on this connection", f.outputs.tryReceive().isFailure)
            val state = f.client.state.value
            assertEquals(ConnectionStatus.Connected, state.connection)
            assertEquals("t1", state.selectedThreadId)
            assertTrue(state.canWrite)
            assertNull(state.error); assertNull(state.threadError)
        }
    }

    @Test fun oversizedFrameEndsOnlyTheRow() = runBlocking<Unit> {
        Fixture(maxFrameChars = 4_000).use { f ->
            f.connect(); f.open("t1")
            f.collect()
            val stream = f.next()
            Fixture.chunk(stream.ws, stream.id, """{"kind":"replace","text":"${"x".repeat(5_000)}","truncated":false,"running":true}""")
            f.awaitInterrupt(stream.id)
            assertEquals(ConnectionStatus.Connected, f.client.state.value.connection)
            assertEquals("t1", f.client.state.value.selectedThreadId)
        }
    }

    @Test fun reconnectSubscribesAgainFromItsOwnFirstFrame() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect(); f.open("t1")
            val (_, views) = f.collect()
            val stream = f.next()
            Fixture.chunk(stream.ws, stream.id, """{"kind":"replace","text":"before","truncated":false,"running":true}""")
            assertEquals("before", views.next().text)
            f.client.disconnect()
            assertFalse(f.client.state.value.commandOutputStreamingSupported)
            delay(100)
            assertTrue(f.outputs.tryReceive().isFailure)
            f.connect(); f.open("t1")
            val second = f.next()
            Fixture.chunk(second.ws, second.id, """{"kind":"append","text":"after","truncated":false,"running":true}""")
            assertEquals("after", views.next().text)
        }
    }
}
