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

/** `forkThread` and `resumeThread`: exact payloads, one attempt each, nothing resent after a refusal or an unknown outcome. */
class ThreadResumeForkSessionTest {
    private enum class Reply { Accept, Reject, Silent }

    private class Fixture(val thread: String, requestTimeoutMillis: Long = 30_000) : AutoCloseable {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = T3Client(scope, requestTimeoutMillis = requestTimeoutMillis, sideChatShellWaitMillis = 700)
        val server = MockWebServer()
        val commands = CopyOnWriteArrayList<JsonObject>()
        @Volatile var shellStream: Pair<WebSocket, String>? = null
        @Volatile var fork = Reply.Accept
        @Volatile var message = Reply.Accept
        @Volatile var queue = Reply.Accept
        @Volatile var retry = Reply.Accept
        @Volatile var rejection = """{"_tag":"OrchestrationV2DispatchCommandError","message":"Failed to dispatch orchestration V2 command","detail":"Another turn is running"}"""
        /** Runs before the continuation is answered. */
        @Volatile var onMessage: () -> Unit = {}
        /** Whether an accepted fork reaches the shell. */
        @Volatile var listFork = true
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
                            // As a live server does while it works on a slow command.
                            if (frame.string("_tag") == "Ping") { webSocket.send("""{"_tag":"Pong"}"""); return }
                            if (frame.string("_tag") != "Request") return
                            val id = frame.string("id")
                            when (frame.string("tag")) {
                                "server.getConfig" -> complete(webSocket, id, config)
                                "subscribeServerConfig" -> chunk(webSocket, id, """{"version":1,"type":"snapshot","config":$config}""")
                                "orchestration.subscribeShell" -> { shellStream = webSocket to id; chunk(webSocket, id, """{"kind":"snapshot","snapshot":{"snapshotSequence":10,"projects":[{"id":"p","title":"P","workspaceRoot":"/w"}],"threads":[$THREADS]}},{"kind":"synchronized"}""") }
                                "orchestration.subscribeThread" -> {
                                    val threadId = frame.obj("payload").string("threadId")
                                    chunk(webSocket, id, """{"kind":"snapshot","projection":${projection(threadId)}},{"kind":"synchronized"}""")
                                }
                                "orchestration.getThreadProjection" -> complete(webSocket, id, projection(frame.obj("payload").string("threadId")))
                                "orchestration.dispatchCommand" -> {
                                    val command = frame.obj("payload"); commands += command
                                    val reply = when (command.string("type")) { "thread.fork" -> fork; "message.dispatch" -> message; "queue.resume" -> queue; "prepared-run.retry" -> retry; else -> Reply.Accept }
                                    if (command.string("type") == "message.dispatch") onMessage()
                                    when (reply) {
                                        Reply.Accept -> {
                                            if (command.string("type") == "thread.fork" && listFork) {
                                                val (ws, shell) = shellStream!!
                                                val row = """{"id":"${command.string("targetThreadId")}","projectId":"p","title":"${command.string("title")}"}"""
                                                chunk(ws, shell, """{"kind":"thread.updated","sequence":11,"thread":$row}""")
                                            }
                                            complete(webSocket, id, """{"sequence":11}""")
                                        }
                                        Reply.Reject -> webSocket.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Failure","cause":[{"_tag":"Fail","error":$rejection}]}}""")
                                        Reply.Silent -> Unit
                                    }
                                }
                            }
                        }
                    })
                    else -> MockResponse().setResponseCode(404)
                }
            }
            server.start()
        }
        fun projection(threadId: String): String = if (threadId == "parent") thread else """{"thread":{"id":"$threadId"},"messages":[],"runs":[],"turnItems":[],"runtimeRequests":[]}"""
        suspend fun connect() {
            client.connect(SavedEnvironment("env", "Fixture", server.url("/").toString(), "bearer-secret"))
            withTimeout(30_000) { client.state.first { it.canWriteThreads } }
        }
        suspend fun select(ready: (ClientState) -> Boolean = { true }): ClientState {
            client.selectThread("parent")
            return withTimeout(30_000) { client.state.first { it.selectedThreadId == "parent" && it.canWrite && ready(it) } }
        }
        fun commands(type: String) = commands.filter { it.string("type") == type }
        override fun close() { client.close(); scope.cancel(); server.shutdown() }
        companion object {
            const val THREADS = """{"id":"parent","projectId":"p","title":"Parent"}"""
            fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
            fun complete(ws: WebSocket, id: String, value: String) { ws.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Success","value":$value}}""") }
            fun chunk(ws: WebSocket, id: String, value: String) { ws.send("""{"_tag":"Chunk","requestId":"$id","values":[$value]}""") }
        }
    }

    private val parent = ThreadTarget("env", "parent")
    private val point = ThreadForkPoint("parent", "r1", "a1")

    private suspend fun failure(block: suspend () -> Unit): Throwable =
        try { block(); fail("Expected a failure"); error("unreachable") } catch (error: Exception) { if (error is CancellationException) throw error; error }

    private fun thread(status: String, requests: String = "", extra: String = "") =
        """{"thread":{"id":"parent"},"messages":[{"id":"a1","role":"assistant","text":"Done"}],"runs":[{"id":"r1","ordinal":1,"status":"$status","startedAt":"2026-11-06T10:00:00Z"}],
            "turnItems":[{"id":"i1","type":"assistant_message","status":"completed","runId":"r1","messageId":"a1","ordinal":1}],"runtimeRequests":[$requests]$extra}"""
    /** Stopped, with a message still waiting in the held queue. */
    private val held = """{"thread":{"id":"parent"},"messages":[{"id":"m2","role":"user","text":"later"}],"runs":[{"id":"r1","ordinal":1,"status":"interrupted","startedAt":"2026-11-06T10:00:00Z"},
        {"id":"r2","ordinal":2,"status":"queued","queueHeld":true,"userMessageId":"m2"}],"turnItems":[],"runtimeRequests":[]}"""
    private val pending = """{"id":"q1","kind":"approval","status":"pending","runId":"r1"}"""

    @Test fun forksOnceAtTheLastCompletedReplyAndKeepsTheSelection() = runBlocking<Unit> {
        Fixture(thread("completed")).use { f ->
            f.connect(); f.select { it.forkPoint != null }
            val id = f.client.forkThread(parent, point)
            val fork = f.commands.single()
            assertEquals(setOf("type", "commandId", "createdBy", "creationSource", "sourceThreadId", "targetThreadId", "sourcePoint", "title"), fork.keys)
            assertEquals("thread.fork", fork.string("type"))
            assertEquals("parent", fork.string("sourceThreadId"))
            assertEquals(id, fork.string("targetThreadId"))
            assertEquals(buildJsonObject { put("type", "run"); put("runId", "r1") }, fork["sourcePoint"])
            assertEquals("Parent fork", fork.string("title"))
            assertEquals("parent", f.client.state.value.selectedThreadId)
            assertTrue(f.client.state.value.threads.any { it.id == id })
        }
    }

    @Test fun aForkThatIsRejectedOrNotListedIsNotSentAgain() = runBlocking<Unit> {
        Fixture(thread("completed")).use { f ->
            f.connect(); f.select { it.forkPoint != null }
            f.fork = Reply.Reject
            assertFalse(failure { f.client.forkThread(parent, point) } is UncertainOutcomeException)
            assertEquals(1, f.commands.size)
            f.fork = Reply.Accept; f.listFork = false
            assertTrue(failure { f.client.forkThread(parent, point) }.message.orEmpty().startsWith("Fork created."))
            assertEquals("The created thread is not deleted", listOf("thread.fork", "thread.fork"), f.commands.map { it.string("type") })
            assertEquals(ConnectionStatus.Connected, f.client.state.value.connection)
        }
    }

    @Test fun anUncertainForkFailsTheSessionAndIsNeverResent() = runBlocking<Unit> {
        Fixture(thread("completed"), requestTimeoutMillis = 1_500).use { f ->
            f.connect(); f.select { it.forkPoint != null }
            f.fork = Reply.Silent
            assertTrue(failure { f.client.forkThread(parent, point) } is UncertainOutcomeException)
            assertEquals(1, f.commands.size)
            assertEquals(ConnectionStatus.Error, f.client.state.value.connection)
        }
    }

    @Test fun nothingIsSentWithoutAForkPointOrARunToResume() = runBlocking<Unit> {
        Fixture(thread("completed", requests = pending)).use { f ->
            f.connect(); f.select { it.requests.isNotEmpty() }
            assertEquals(FORK_UNAVAILABLE, failure { f.client.forkThread(parent, point) }.message)
            failure { f.client.resumeThread(parent, "r1") }
            f.client.disconnect()
            failure { f.client.forkThread(parent, point) }; failure { f.client.resumeThread(parent, "r1") }
            assertTrue(f.commands.isEmpty())
        }
    }

    @Test fun resumeContinuesTheStoppedRunOnce() = runBlocking<Unit> {
        Fixture(thread("interrupted")).use { f ->
            f.connect()
            assertEquals(RunResume("r1"), f.select { it.runResume != null }.runResume)
            f.client.resumeThread(parent, "r1")
            val message = f.commands.single()
            assertEquals("message.dispatch", message.string("type"))
            assertEquals("parent", message.string("threadId"))
            assertEquals("r1", message.string("manualContinuationOfRunId"))
            assertEquals("Continue where you left off.", message.string("text"))
            assertEquals(JsonArray(emptyList()), message["attachments"])
            assertEquals(buildJsonObject { put("type", "start_immediately") }, message["dispatchMode"])
            assertTrue(message.string("messageId").isNotBlank() && message.string("commandId").isNotBlank())
        }
    }

    @Test fun resumeReleasesAHeldQueueOnlyAfterTheContinuationWasAccepted() = runBlocking<Unit> {
        Fixture(held).use { f ->
            f.connect(); f.select { it.runResume != null && it.queueHeld }
            f.message = Reply.Reject
            failure { f.client.resumeThread(parent, "r1") }
            assertEquals(listOf("message.dispatch"), f.commands.map { it.string("type") })
            f.message = Reply.Accept
            f.client.resumeThread(parent, "r1")
            assertEquals(listOf("message.dispatch", "message.dispatch", "queue.resume"), f.commands.map { it.string("type") })
        }
    }

    @Test fun anUncertainResumeFailsTheSessionAndLeavesTheQueueHeld() = runBlocking<Unit> {
        Fixture(held, requestTimeoutMillis = 1_500).use { f ->
            f.connect(); f.select { it.runResume != null && it.queueHeld }
            f.message = Reply.Silent
            assertTrue(failure { f.client.resumeThread(parent, "r1") } is UncertainOutcomeException)
            assertEquals(listOf("message.dispatch"), f.commands.map { it.string("type") })
            assertEquals(ConnectionStatus.Error, f.client.state.value.connection)
        }
    }

    @Test fun aPendingRequestBlocksResume() = runBlocking<Unit> {
        Fixture(thread("interrupted", requests = pending)).use { f ->
            f.connect()
            assertEquals(RunResume("r1", blocked = true), f.select { it.runResume != null }.runResume)
            assertEquals("Answer the pending request first", failure { f.client.resumeThread(parent, "r1") }.message)
            assertTrue(f.commands.isEmpty())
        }
    }

    @Test fun aForkOrResumeShownForSomethingElseSendsNothing() = runBlocking<Unit> {
        Fixture(thread("interrupted")).use { f ->
            f.connect(); f.select { it.forkPoint != null && it.runResume != null }
            assertEquals(FORK_UNAVAILABLE, failure { f.client.forkThread(parent, point.copy(runId = "r0", messageId = "a0")) }.message)
            failure { f.client.forkThread(ThreadTarget("env", "other"), point) }
            failure { f.client.forkThread(ThreadTarget("elsewhere", "parent"), point) }
            failure { f.client.resumeThread(parent, "r0") }
            failure { f.client.resumeThread(ThreadTarget("env", "other"), "r1") }
            failure { f.client.resumeQueue(parent) }
            assertTrue(f.commands.isEmpty())
            assertEquals(ConnectionStatus.Connected, f.client.state.value.connection)
        }
    }

    @Test fun aHeldQueueIsNotReleasedAloneOnceARunCanBeResumed() = runBlocking<Unit> {
        Fixture(held).use { f ->
            f.connect(); f.select { it.runResume != null && it.queueHeld }
            failure { f.client.resumeQueue(parent) }
            assertTrue(f.commands.isEmpty())
        }
    }

    @Test fun aHeldQueueIsNotReleasedWhileTheThreadWorks() = runBlocking<Unit> {
        Fixture(held.replace("interrupted", "running")).use { f ->
            f.connect(); f.select { it.threadBusy && it.queueHeld && it.runResume == null }
            failure { f.client.resumeQueue(parent) }
            assertTrue(f.commands.isEmpty())
        }
    }

    @Test fun leavingTheThreadAfterTheContinuationStillReleasesItsQueue() = runBlocking<Unit> {
        Fixture(held).use { f ->
            f.connect(); f.select { it.runResume != null && it.queueHeld }
            f.onMessage = { f.scope.launch(Dispatchers.Unconfined) { f.client.selectThread("other") } }
            f.client.resumeThread(parent, "r1")
            assertEquals(listOf("message.dispatch", "queue.resume"), f.commands.map { it.string("type") })
            assertEquals("parent", f.commands.last().string("threadId"))
            assertEquals("other", f.client.state.value.selectedThreadId)
        }
    }

    @Test fun aFailedQueueReleaseDoesNotFailTheAcceptedContinuation() = runBlocking<Unit> {
        Fixture(held, requestTimeoutMillis = 1_500).use { f ->
            f.connect(); f.select { it.runResume != null && it.queueHeld }
            f.queue = Reply.Reject
            f.client.resumeThread(parent, "r1")
            assertEquals(ConnectionStatus.Connected, f.client.state.value.connection)
            f.commands.clear(); f.queue = Reply.Silent
            f.client.resumeThread(parent, "r1")
            assertEquals(listOf("message.dispatch", "queue.resume"), f.commands.map { it.string("type") })
            assertEquals("an unknown outcome still fails the session", ConnectionStatus.Error, f.client.state.value.connection)
        }
    }

    @Test fun disconnectClearsTheResumeAndForkOffers() = runBlocking<Unit> {
        Fixture(thread("interrupted")).use { f ->
            f.connect(); f.select { it.forkPoint != null && it.runResume != null }
            f.client.disconnect()
            assertNull(f.client.state.value.runResume); assertNull(f.client.state.value.forkPoint)
        }
    }

    private val failedSetup = """{"thread":{"id":"parent"},"messages":[],"runs":[{"id":"r1","ordinal":1,"status":"failed","completedAt":"T1","workspacePreparation":{"type":"worktree"}}],
        "turnItems":[{"id":"e1","type":"error","status":"failed","runId":"r1","ordinal":1,"failure":{"code":"workspace_preparation_failed","message":"branch exists"}}],"runtimeRequests":[]}"""
    private val retry = SetupRetry("parent", "r1", "T1")
    private suspend fun Fixture.selectFailedSetup() = select { state -> state.activities.any { it.setupRetry != null } }

    @Test fun aSetupRetryIsSentOnceWithItsRun() = runBlocking<Unit> {
        Fixture(failedSetup).use { f ->
            f.connect(); f.selectFailedSetup()
            f.client.retryWorkspacePreparation("env", retry)
            val command = f.commands.single()
            assertEquals(setOf("type", "commandId", "threadId", "runId"), command.keys)
            assertEquals("prepared-run.retry", command.string("type"))
            assertEquals("parent", command.string("threadId"))
            assertEquals("r1", command.string("runId"))
            assertTrue(command.string("commandId").isNotBlank())
        }
    }

    @Test fun aRefusedSetupRetryOrResumeCarriesTheServersReason() = runBlocking<Unit> {
        Fixture(failedSetup).use { f ->
            f.connect(); f.selectFailedSetup()
            f.retry = Reply.Reject
            val refused = failure { f.client.retryWorkspacePreparation("env", retry) }
            assertTrue(refused is RunCommandRefused); assertEquals("Another turn is running", refused.message)
            assertEquals(1, f.commands.size)
            assertEquals(ConnectionStatus.Connected, f.client.state.value.connection)
        }
        Fixture(thread("interrupted")).use { f ->
            f.connect(); f.select { it.runResume != null }
            f.message = Reply.Reject
            val refused = failure { f.client.resumeThread(parent, "r1") }
            assertTrue(refused is RunCommandRefused); assertEquals("Another turn is running", refused.message)
        }
    }

    @Test fun aRefusalWithoutAUserFacingReasonKeepsTheGeneralError() = runBlocking<Unit> {
        listOf(
            """{"_tag":"OrchestrationV2DispatchCommandError","message":"Failed to dispatch orchestration V2 command"}""",
            """{"_tag":"SomethingElse","message":"internal","detail":"internal"}""",
        ).forEach { rejection ->
            Fixture(failedSetup).use { f ->
                f.connect(); f.selectFailedSetup()
                f.rejection = rejection; f.retry = Reply.Reject
                val refused = failure { f.client.retryWorkspacePreparation("env", retry) }
                assertFalse(refused is RunCommandRefused)
                assertFalse(refused.message.orEmpty().contains("internal"))
                assertFalse(refused.message.orEmpty().contains("orchestration V2"))
            }
        }
    }

    @Test fun aSlowSetupRetryOutlastsAnOrdinaryRequest() = runBlocking<Unit> {
        Fixture(failedSetup, requestTimeoutMillis = 1_500).use { f ->
            f.connect(); f.selectFailedSetup()
            f.retry = Reply.Silent
            val sending = async { runCatching { f.client.retryWorkspacePreparation("env", retry) } }
            delay(2_500)
            if (sending.isCompleted) throw AssertionError("The retry ended early", sending.await().exceptionOrNull())
            assertEquals(ConnectionStatus.Connected, f.client.state.value.connection)
            f.client.disconnect()
            assertTrue(sending.await().isFailure)
            assertEquals(1, f.commands.size)
        }
    }

    @Test fun aSetupRetryNoLongerOfferedSendsNothing() = runBlocking<Unit> {
        Fixture(failedSetup).use { f ->
            f.connect(); f.selectFailedSetup()
            failure { f.client.retryWorkspacePreparation("env", retry.copy(stoppedAt = "T0")) }
            failure { f.client.retryWorkspacePreparation("env", retry.copy(threadId = "other")) }
            failure { f.client.retryWorkspacePreparation("elsewhere", retry) }
            f.client.disconnect()
            failure { f.client.retryWorkspacePreparation("env", retry) }
            assertTrue(f.commands.isEmpty())
        }
    }
}
