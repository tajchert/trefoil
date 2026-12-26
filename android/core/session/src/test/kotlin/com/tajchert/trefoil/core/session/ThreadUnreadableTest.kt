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

/** A thread the server cannot read fails on its own; the connection and every other thread stay usable. */
class ThreadUnreadableTest {
    private class Fixture : AutoCloseable {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = T3Client(scope)
        val server = MockWebServer()
        /** The `cause` a `broken` subscription exits with; null serves it like any thread. */
        @Volatile var cause: String? = """[{"_tag":"Fail","error":{"_tag":"OrchestrationV2GetThreadProjectionError","message":"$REASON"}}]"""
        /** Answers the `/bounded` refetch. */
        @Volatile var bounded: MockResponse = MockResponse().setResponseCode(404)
        @Volatile var projection: String? = null
        @Volatile var threadSocket: Pair<WebSocket, String>? = null
        init {
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when {
                    request.path == "/.well-known/t3/environment" -> json("""{"environmentId":"env","orchestrationProtocolVersion":2}""")
                    request.path == "/api/auth/session" -> json("""{"authenticated":true,"permissions":["orchestration:read","orchestration:operate"]}""")
                    request.path == "/api/auth/websocket-ticket/rpc" -> json("""{"ticket":"rpc"}""")
                    request.path.orEmpty().contains("/bounded") -> bounded
                    request.path.orEmpty().startsWith("/ws?") -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val frame = EffectRpc.decode(text).single()
                            if (frame.string("_tag") != "Request") return
                            val id = frame.string("id")
                            when (frame.string("tag")) {
                                "server.getConfig" -> exit(webSocket, id, """{"_tag":"Success","value":{"providers":[],"environment":{"capabilities":{}},"settings":{}}}""")
                                "subscribeServerConfig" -> chunk(webSocket, id, """{"version":1,"type":"snapshot","config":{"providers":[],"environment":{"capabilities":{}},"settings":{}}}""")
                                "orchestration.subscribeShell" -> chunk(webSocket, id, """{"kind":"snapshot","snapshot":{"snapshotSequence":10,"projects":[{"id":"p","title":"P","workspaceRoot":"/w"}],"threads":[{"id":"fine","projectId":"p","title":"Fine"},{"id":"broken","projectId":"p","title":"Broken"}]}},{"kind":"synchronized"}""")
                                "orchestration.subscribeThread" -> {
                                    val threadId = frame.obj("payload").string("threadId")
                                    val failure = cause.takeIf { threadId == "broken" }
                                    threadSocket = webSocket to id
                                    if (failure != null) exit(webSocket, id, """{"_tag":"Failure","cause":$failure}""")
                                    else chunk(webSocket, id, """{"kind":"snapshot","projection":{"thread":{"id":"$threadId"},"messages":[{"id":"m","role":"user","text":"Hello"}],"runs":[],"turnItems":[],"runtimeRequests":[]}},{"kind":"synchronized"}""")
                                }
                                "orchestration.getThreadProjection" -> projection?.let { exit(webSocket, id, it) }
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
            await { it.canWriteThreads }
        }
        suspend fun await(matches: (ClientState) -> Boolean) = withTimeout(30_000) { client.state.first(matches) }
        /** Opens `broken` while it is readable, then sends an event that makes the client read it again. */
        suspend fun openThenRefetch() {
            cause = null
            connect()
            client.selectThread("broken")
            await { it.selectedThreadId == "broken" && it.canWrite }
            val (ws, id) = threadSocket!!
            chunk(ws, id, """{"kind":"event","sequence":11,"event":{"type":"thread.updated"}}""")
        }
        override fun close() { client.close(); scope.cancel(); server.shutdown() }
        companion object {
            fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
            fun exit(ws: WebSocket, id: String, exit: String) { ws.send("""{"_tag":"Exit","requestId":"$id","exit":$exit}""") }
            fun chunk(ws: WebSocket, id: String, values: String) { ws.send("""{"_tag":"Chunk","requestId":"$id","values":[$values]}""") }
        }
    }

    private fun assertOnlyThreadFailed(state: ClientState, reason: String) {
        assertEquals(reason, state.threadError)
        assertEquals("broken", state.selectedThreadId)
        assertEquals(ConnectionStatus.Connected, state.connection)
        assertNull(state.error)
        assertFalse(state.canWrite)
        assertTrue(state.canWriteThreads)
    }

    @Test fun aRejectedThreadFailsAloneAndRetriesWhenSelectedAgain() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            f.client.selectThread("broken")
            assertOnlyThreadFailed(f.await { it.threadError != null }, REASON)
            // Another thread opens on the same connection and clears the reason.
            f.client.selectThread("fine")
            assertNull(f.await { it.selectedThreadId == "fine" && it.canWrite }.threadError)
            f.client.selectThread("broken")
            f.await { it.selectedThreadId == "broken" && it.threadError == REASON }
            // Selecting it again is the retry.
            f.cause = null
            f.client.selectThread("broken")
            val open = f.await { it.selectedThreadId == "broken" && it.canWrite }
            assertNull(open.threadError)
            assertEquals(listOf("m"), open.messages.map { it.id })
        }
    }

    @Test fun aRejectionWithoutAReasonStillSaysSomething() = runBlocking<Unit> {
        Fixture().use { f ->
            f.cause = """[{"_tag":"Die","defect":"boom"}]"""
            f.connect()
            f.client.selectThread("broken")
            assertOnlyThreadFailed(f.await { it.threadError != null }, THREAD_UNREADABLE)
        }
    }

    @Test fun aRefreshTheServerRejectsKeepsTheRowsAndTheConnection() = runBlocking<Unit> {
        Fixture().use { f ->
            f.projection = """{"_tag":"Failure","cause":[{"_tag":"Fail","error":{"_tag":"OrchestrationV2GetThreadProjectionError","message":"$REASON"}}]}"""
            f.openThenRefetch()
            val failed = f.await { it.threadError != null }
            assertOnlyThreadFailed(failed, REASON)
            assertEquals(listOf("m"), failed.messages.map { it.id })
        }
    }

    @Test fun aBoundedReadTheServerRejectsFailsOnlyTheThread() = runBlocking<Unit> {
        Fixture().use { f ->
            f.bounded = Fixture.json("""{"_tag":"EnvironmentInternalError","message":"$REASON"}""").setResponseCode(500)
            f.openThenRefetch()
            assertOnlyThreadFailed(f.await { it.threadError != null }, REASON)
        }
    }

    @Test fun aRefusedSignInDuringARefreshStillFailsTheConnection() = runBlocking<Unit> {
        Fixture().use { f ->
            f.bounded = Fixture.json("{}").setResponseCode(403)
            f.openThenRefetch()
            assertNull(f.await { it.connection == ConnectionStatus.Error }.threadError)
        }
    }

    private companion object { const val REASON = "Thread broken has an unreadable event" }
}
