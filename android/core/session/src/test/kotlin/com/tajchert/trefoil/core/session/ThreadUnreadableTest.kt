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
        /** The threads `orchestration.getThreadFamily` lists on a [slim] shell; null rejects the read. */
        @Volatile var family: String? = null
        @Volatile var slim = false
        @Volatile var listsBroken = true
        @Volatile var shell: Pair<WebSocket, String>? = null
        val threadSubscriptions = java.util.concurrent.atomic.AtomicInteger()
        @Volatile var threadSocket: Pair<WebSocket, String>? = null
        init {
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when {
                    request.path == "/.well-known/t3/environment" -> json("""{"environmentId":"env","orchestrationProtocolVersion":2${if (slim) SLIM else ""}}""")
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
                                "orchestration.getThreadFamily" -> exit(webSocket, id, family?.let { """{"_tag":"Success","value":{"snapshotSequence":20,"threads":[$it]}}""" } ?: """{"_tag":"Failure","cause":[{"_tag":"Die","defect":"boom"}]}""")
                                "orchestration.subscribeShell" -> { shell = webSocket to id; chunk(webSocket, id, """{"kind":"snapshot","snapshot":{"snapshotSequence":10,"projects":[{"id":"p","title":"P","workspaceRoot":"/w"}],"threads":[{"id":"fine","projectId":"p","title":"Fine"}${if (listsBroken) ",$BROKEN" else ""}]${if (slim) CUT else ""}}},{"kind":"synchronized"}""") }
                                "orchestration.subscribeThread" -> {
                                    val threadId = frame.obj("payload").string("threadId")
                                    val failure = cause.takeIf { threadId == "broken" }
                                    threadSocket = webSocket to id
                                    if (threadId == "broken") threadSubscriptions.incrementAndGet()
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
        fun shellDelta(value: String) = shell!!.let { (ws, id) -> chunk(ws, id, value) }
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
            f.bounded = Fixture.json("""{"_tag":"EnvironmentInternalError","code":"internal_error","reason":"orchestration_thread_bounded_snapshot_failed","detail":"$REASON","traceId":"t"}""").setResponseCode(500)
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

    @Test fun aRefusedSignInOnTheStreamFailsTheConnection() = runBlocking<Unit> {
        Fixture().use { f ->
            f.cause = """[{"_tag":"Fail","error":{"_tag":"EnvironmentAuthorizationError","message":"no"}}]"""
            f.connect()
            f.client.selectThread("broken")
            assertNull(f.await { it.connection == ConnectionStatus.Error || it.threadError != null }.threadError)
        }
    }

    @Test fun aStatusWithoutAThreadErrorFailsTheConnectionAsBefore() = runBlocking<Unit> {
        for ((status, body) in listOf(429 to "{}", 500 to "", 500 to """{"message":"proxy"}""", 502 to "<html>", 503 to "{}", 504 to "", 530 to "error code: 1033")) {
            Fixture().use { f ->
                f.bounded = Fixture.json(body).setResponseCode(status)
                f.openThenRefetch()
                assertNull("$status", f.await { it.connection == ConnectionStatus.Error || it.threadError != null }.threadError)
            }
        }
    }

    @Test fun anEndedOrInterruptedStreamFailsTheConnectionAsBefore() = runBlocking<Unit> {
        for (exit in listOf("""{"_tag":"Success","value":null}""", """{"_tag":"Failure","cause":[{"_tag":"Interrupt","fiberId":1}]}""")) {
            Fixture().use { f ->
                f.cause = null
                f.connect()
                f.client.selectThread("broken")
                f.await { it.selectedThreadId == "broken" && it.canWrite }
                val (ws, id) = f.threadSocket!!
                Fixture.exit(ws, id, exit)
                assertNull(f.await { it.connection == ConnectionStatus.Error || it.threadError != null }.threadError)
            }
        }
    }

    private fun assertClosed(state: ClientState) {
        assertNull(state.selectedThreadId)
        assertNull(state.threadError)
        assertEquals(ConnectionStatus.Connected, state.connection)
        assertTrue(state.canWriteThreads)
    }

    @Test fun aThreadTheServerSaysIsGoneCloses() = runBlocking<Unit> {
        // The refetch after `thread.deleted`: over HTTP, then over the RPC.
        Fixture().use { f ->
            f.bounded = Fixture.json("""{"_tag":"EnvironmentResourceNotFoundError","code":"not_found","reason":"thread_not_found","traceId":"t"}""").setResponseCode(404)
            f.openThenRefetch()
            assertClosed(f.await { it.selectedThreadId == null || it.threadError != null || it.connection == ConnectionStatus.Error })
        }
        Fixture().use { f ->
            f.projection = """{"_tag":"Failure","cause":$NOT_FOUND}"""
            f.openThenRefetch()
            assertClosed(f.await { it.selectedThreadId == null || it.threadError != null || it.connection == ConnectionStatus.Error })
        }
        // The subscription itself.
        Fixture().use { f ->
            f.connect()
            f.client.selectThread("broken")
            f.await { it.threadError != null }
            f.cause = NOT_FOUND
            f.client.selectThread("broken")
            assertClosed(f.await { it.selectedThreadId == null })
        }
    }

    @Test fun aFailedThreadClosesWhenTheShellRemovesIt() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            f.client.selectThread("broken")
            f.await { it.threadError != null }
            f.shellDelta(REMOVED)
            assertClosed(f.await { it.selectedThreadId == null })
        }
    }

    @Test fun aThreadTheShellRemovedClosesWhenItFails() = runBlocking<Unit> {
        Fixture().use { f ->
            f.cause = null
            f.connect()
            f.client.selectThread("broken")
            f.await { it.selectedThreadId == "broken" && it.canWrite }
            f.shellDelta(REMOVED)
            f.await { state -> state.threads.none { it.id == "broken" } }
            val (ws, id) = f.threadSocket!!
            Fixture.exit(ws, id, """{"_tag":"Failure","cause":[{"_tag":"Fail","error":{"_tag":"OrchestrationV2GetThreadProjectionError","message":"$REASON"}}]}""")
            assertClosed(f.await { it.selectedThreadId == null || it.connection == ConnectionStatus.Error })
        }
    }

    @Test fun aSlimShellAsksForTheFamilyBeforeItClosesAFailedThread() = runBlocking<Unit> {
        Fixture().use { f ->
            f.slim = true; f.listsBroken = false; f.family = BROKEN
            f.connect()
            f.client.selectThread("broken")
            // Left out of the slim shell but still there: the reason stays, without subscribing over and over.
            assertOnlyThreadFailed(f.await { state -> state.threadError != null && state.threads.any { it.id == "broken" } }, REASON)
            delay(200)
            assertOnlyThreadFailed(f.client.state.value, REASON)
            assertEquals(1, f.threadSubscriptions.get())
            // Deleted meanwhile: the family no longer has it.
            f.family = ""
            f.shellDelta(REMOVED.replace("11", "21"))
            assertClosed(f.await { it.selectedThreadId == null })
        }
    }

    @Test fun retryOfAnUnlistedThreadAsksASlimServerFirst() = runBlocking<Unit> {
        Fixture().use { f ->
            f.slim = true; f.listsBroken = false; f.family = null
            f.connect()
            f.client.selectThread("broken")
            f.await { it.threadError != null }
            delay(200)
            // The family could not be read, so nothing says it is gone.
            assertOnlyThreadFailed(f.client.state.value, REASON)
            f.family = ""
            f.client.selectThread("broken")
            assertClosed(f.await { it.selectedThreadId == null })
            assertEquals(1, f.threadSubscriptions.get())
        }
    }

    @Test fun theReasonIsNotKeptForTheNextConnection() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            f.client.selectThread("broken")
            f.await { it.threadError != null }
            f.cause = null
            val seen = java.util.concurrent.ConcurrentLinkedQueue<ClientState>()
            // Straight from the live connection, as a reconnect or an environment switch does.
            val watch = f.scope.launch(Dispatchers.Unconfined) { f.client.state.collect { seen += it } }
            f.connect()
            watch.cancel()
            val after = seen.dropWhile { it.connection == ConnectionStatus.Connected }
            assertTrue(after.any { it.connection == ConnectionStatus.Connecting })
            assertTrue(after.all { it.threadError == null })
        }
    }

    @Test fun aLongReasonIsCut() = runBlocking<Unit> {
        Fixture().use { f ->
            f.cause = """[{"_tag":"Fail","error":{"_tag":"OrchestrationV2GetThreadProjectionError","message":"${"x".repeat(5_000)}"}}]"""
            f.connect()
            f.client.selectThread("broken")
            assertEquals("x".repeat(MAX_THREAD_ERROR_CHARS), f.await { it.threadError != null }.threadError)
        }
    }

    private companion object {
        const val SLIM = ""","capabilities":{"shellThreadFamilies":true,"shellOlderSettled":true}"""
        const val CUT = ""","olderSettled":{"before":"2026-11-01T00:00:00Z","asOfSequence":10,"counts":[]}"""
        const val BROKEN = """{"id":"broken","projectId":"p","title":"Broken"}"""
        const val REMOVED = """{"kind":"thread.removed","sequence":11,"location":"active","threadId":"broken"}"""
        /** As Effect encodes the defect chain (see protocol/ISSUES.md). */
        const val NOT_FOUND = """[{"_tag":"Fail","error":{"_tag":"OrchestrationV2GetThreadProjectionError","threadId":"broken","message":"Failed to load orchestration V2 thread broken","cause":{"name":"OrchestratorProjectionError","message":"m","cause":{"name":"ProjectionStoreThreadNotFoundError","message":"m"}}}}]"""
        const val REASON = "Thread broken has an unreadable event"
    }
}
