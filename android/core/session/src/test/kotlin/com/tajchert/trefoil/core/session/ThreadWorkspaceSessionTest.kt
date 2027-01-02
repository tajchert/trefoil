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

/** Workspace moves, handoff adoption, the folder check, and the new shell/item fields. */
class ThreadWorkspaceSessionTest {
    private fun json(value: String) = Json.parseToJsonElement(value).jsonObject

    @Test fun shellRowsCarryWorkspaceAndLinkFields() {
        val old = threadSummary(json("""{"id":"t","projectId":"p","title":"T"}"""))
        assertNull(old.worktreePath); assertNull(old.lastError); assertNull(old.linkOrigin); assertNull(old.delegatedFrom)
        val row = threadSummary(json("""{"id":"thread:import:a","projectId":"p","title":"T","worktreePath":"/wt","lastError":"boom",
            "linkOrigin":{"sessionId":"s","label":"Laptop","access":"operate"},"delegatedFrom":{"environmentId":"e","threadId":"pt","title":"Parent"}}"""))
        assertEquals("/wt", row.worktreePath)
        // A worktree path is sent back exactly as reported: edge spaces are part of the path, never trimmed.
        assertEquals(" /wt dir ", threadSummary(json("""{"id":"t","projectId":"p","title":"T","worktreePath":" /wt dir "}""")).worktreePath)
        assertEquals("boom", row.lastError)
        assertEquals(ThreadLinkOrigin("Laptop", "operate", adopted = false), row.linkOrigin)
        assertEquals(ThreadDelegatedFrom("e", "pt", "Parent"), row.delegatedFrom)
        assertTrue(row.isAwaitingAdoption)
        assertEquals("A thread a captain took over", ThreadDelegatedFrom("e", "pt", "Parent", claimId = "c1"),
            threadSummary(json("""{"id":"t","projectId":"p","title":"T","delegatedFrom":{"environmentId":"e","threadId":"pt","title":"Parent","claimId":"c1"}}""")).delegatedFrom)
        val adopted = threadSummary(json("""{"id":"t","projectId":"p","title":"T","linkOrigin":{"sessionId":"s","label":"L","adopted":true}}"""))
        assertTrue(adopted.linkOrigin!!.adopted)
        assertNull("MCP-launched threads store null", threadSummary(json("""{"id":"t","projectId":"p","title":"T","delegatedFrom":null}""")).delegatedFrom)
        assertNull("An origin needs its session", threadLinkOrigin(json("""{"label":"L"}""")))
        assertFalse("Only a JSON true adopts", threadLinkOrigin(json("""{"sessionId":"s","label":"L","adopted":"true"}"""))!!.adopted)
        assertEquals("A nested runtime error is read too", "gone",
            threadSummary(json("""{"id":"t","projectId":"p","title":"T","runtime":{"lastError":"gone"}}""")).lastError)
    }

    @Test fun shellCacheStillDecodesRowsWithoutTheNewFields() {
        val decoded = Json { ignoreUnknownKeys = true }.decodeFromString(ThreadSummary.serializer(), """{"id":"t","projectId":"p","title":"T"}""")
        assertNull(decoded.linkOrigin)
        val row = ThreadSummary("t", "p", "T", worktreePath = "/wt", linkOrigin = ThreadLinkOrigin("L", "operate"), delegatedFrom = ThreadDelegatedFrom("e", "t2"))
        assertEquals(row, Json.decodeFromString(ThreadSummary.serializer(), Json.encodeToString(ThreadSummary.serializer(), row)))
    }

    @Test fun truncatedNotificationsAreMarked() {
        val projection = json("""{"thread":{"id":"t"},"turnItems":[
            {"id":"n1","type":"notification","detail":"partial","detailTruncated":true},
            {"id":"n2","type":"notification","detail":"full"},
            {"id":"n3","type":"notification","detail":"x","detailTruncated":"true"}]}""")
        assertEquals(listOf(true, false, false), toolActivities(projection).filter { it.kind == "notification" }.map { it.detailTruncated })
    }

    @Test fun capabilityNeedsAJsonTrue() {
        fun config(value: String?) = json("""{"environment":{"capabilities":{${value?.let { "\"threadWorkspaceMoves\":$it" }.orEmpty()}}}}""")
        assertTrue(threadWorkspaceMovesSupported(config("true")))
        assertFalse(threadWorkspaceMovesSupported(config(null)))
        assertFalse(threadWorkspaceMovesSupported(config("\"true\"")))
        assertFalse(threadWorkspaceMovesSupported(config("false")))
        assertFalse(threadWorkspaceMovesSupported(json("{}")))
    }

    @Test fun payloadsAndReplies() {
        assertEquals(json("""{"threadId":"t","target":{"type":"project","projectId":"p2"}}"""), threadMoveWorkspacePayload("t", ThreadWorkspaceTarget.Project("p2")))
        assertEquals(json("""{"threadId":"t","target":{"type":"scratch"}}"""), threadMoveWorkspacePayload("t", ThreadWorkspaceTarget.Scratch))
        assertEquals(json("""{"threadId":"t","target":{"type":"directory","path":"/a"}}"""), threadMoveWorkspacePayload("t", ThreadWorkspaceTarget.Directory(" /a ")))
        assertEquals(json("""{"threadId":"t","target":{"type":"project-directory","path":"/b"}}"""), threadMoveWorkspacePayload("t", ThreadWorkspaceTarget.ProjectDirectory("/b")))
        assertEquals(ThreadWorkspaceMove("p2", "/b"), threadWorkspaceMove(json("""{"projectId":"p2","cwd":"/b"}""")))
        assertNull(threadWorkspaceMove(json("""{"projectId":"p2"}""")))
        assertEquals(json("""{"threadId":"t"}"""), threadHandoffAdoptPayload("t"))
        assertEquals(json("""{"paths":["/w"]}"""), filesystemMetadataPayload("/w"))
        assertTrue(filesystemPathIsDirectory(json("""{"entries":[{"kind":"directory"}]}""")))
        assertFalse(filesystemPathIsDirectory(json("""{"entries":[null]}""")))
        assertFalse(filesystemPathIsDirectory(json("""{"entries":[{"kind":"file","byteLength":3}]}""")))
        assertFalse(filesystemPathIsDirectory(json("""{"entries":[{"kind":"other"}]}""")))
        assertTrue("A malformed entry is a failed check, not a missing folder", runCatching { filesystemPathIsDirectory(json("""{"entries":[{}]}""")) }.isFailure)
        assertTrue(runCatching { filesystemPathIsDirectory(json("""{"entries":[{"kind":"symlink"}]}""")) }.isFailure)
        assertTrue(runCatching { filesystemPathIsDirectory(json("""{"entries":["x"]}""")) }.isFailure)
        assertTrue(runCatching { filesystemPathIsDirectory(json("""{"entries":[]}""")) }.isFailure)
        assertTrue(runCatching { filesystemPathIsDirectory(json("{}")) }.isFailure)
    }

    private class Fixture(capabilities: String = """"threadWorkspaceMoves":true""", requestTimeoutMillis: Long = 30_000, scratchRoot: String? = null) : AutoCloseable {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = T3Client(scope, requestTimeoutMillis = requestTimeoutMillis)
        val server = MockWebServer()
        val calls = CopyOnWriteArrayList<Pair<String, JsonObject>>()
        /** Exit cause sent when [reply] answers null. */
        @Volatile var failure: String = """[{"_tag":"Fail","error":{"_tag":"OrchestrationDispatchCommandError","message":"Thread has unfinished work"}}]"""
        /** Reply value per tag; null answers with [failure], [SILENT] never answers. */
        @Volatile var reply: (String) -> String? = { tag ->
            when (tag) {
                "threads.moveWorkspace" -> """{"projectId":"p2","cwd":"/w2"}"""
                "filesystem.getMetadata" -> """{"entries":[{"kind":"directory"}]}"""
                else -> "{}"
            }
        }
        init {
            val config = """{"providers":[],"environment":{"capabilities":{$capabilities}},"settings":{}${scratchRoot?.let { ",\"scratchWorkspaceRoot\":\"$it\"" }.orEmpty()}}"""
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when {
                    request.path == "/.well-known/t3/environment" -> json("""{"environmentId":"env","orchestrationProtocolVersion":2}""")
                    request.path == "/api/auth/session" -> json("""{"authenticated":true,"permissions":["orchestration:read","orchestration:operate"]}""")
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
                                "threads.moveWorkspace", "threadHandoff.adopt", "filesystem.getMetadata" -> {
                                    calls += tag to frame.obj("payload")
                                    val answer = reply(tag)
                                    if (answer == SILENT) return
                                    answer?.let { complete(webSocket, id, it) }
                                        ?: webSocket.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Failure","cause":${if (tag == "threadHandoff.adopt" && failure.contains("OrchestrationDispatchCommandError")) failure.replace("OrchestrationDispatchCommandError", "ThreadHandoffError") else failure}}}""")
                                }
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
        fun calls(tag: String) = calls.filter { it.first == tag }.map { it.second }
        override fun close() { client.close(); scope.cancel(); server.shutdown() }
        companion object {
            const val SILENT = "silent"
            fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
            fun complete(ws: WebSocket, id: String, value: String) { ws.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Success","value":$value}}""") }
            fun chunk(ws: WebSocket, id: String, value: String) { ws.send("""{"_tag":"Chunk","requestId":"$id","values":[$value]}""") }
        }
    }

    @Test fun scratchProjectsMatchTheServerScratchRoot() {
        assertTrue(isScratchProject("/w/", false, " /w "))
        assertFalse(isScratchProject("/w/app", false, "/w"))
        assertFalse("No scratch root, no wire flag", isScratchProject("/w", false, null))
        assertTrue("The wire flag alone", isScratchProject("/elsewhere", true, null))
        assertTrue("Windows paths compare case-blind", isScratchProject("C:/Users/Me/Scratch/", false, "c:\\users\\me\\scratch"))
        assertFalse("POSIX paths do not", isScratchProject("/W", false, "/w"))
        assertEquals("/", normalizeProjectPath("/"))
        assertEquals("c:\\", normalizeProjectPath("C:"))
        assertEquals("/w", scratchWorkspaceRoot(json("""{"scratchWorkspaceRoot":" /w "}""")))
        assertNull(scratchWorkspaceRoot(json("""{"scratchWorkspaceRoot":1}""")))
        assertFalse("Old cache rows decode as non-scratch",
            Json { ignoreUnknownKeys = true }.decodeFromString(Project.serializer(), """{"id":"p","title":"P"}""").isScratch)
    }

    @Test fun shellProjectsAtTheScratchRootAreScratch() = runBlocking<Unit> {
        Fixture(scratchRoot = "/w/").use { f ->
            f.connect()
            withTimeout(30_000) { f.client.state.first { it.projects.isNotEmpty() } }
            assertTrue(f.client.state.value.projects.single().isScratch)
        }
        Fixture().use { f ->
            f.connect()
            withTimeout(30_000) { f.client.state.first { it.projects.isNotEmpty() } }
            assertFalse(f.client.state.value.projects.single().isScratch)
        }
    }

    @Test fun capabilityIsPublishedOnConnectAndClearedOnDisconnect() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            assertTrue(f.client.state.value.threadWorkspaceMovesSupported)
            f.client.disconnect()
            assertFalse(f.client.state.value.threadWorkspaceMovesSupported)
        }
        Fixture(capabilities = "").use { f -> f.connect(); assertFalse(f.client.state.value.threadWorkspaceMovesSupported) }
    }

    @Test fun moveIsSentOnceAndReturnsTheNewWorkspace() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            assertEquals(ThreadWorkspaceMove("p2", "/w2"), f.client.moveThreadWorkspace("env", "t", ThreadWorkspaceTarget.Scratch))
            assertEquals(listOf(json("""{"threadId":"t","target":{"type":"scratch"}}""")), f.calls("threads.moveWorkspace"))
        }
    }

    @Test fun moveIsRefusedLocallyWithoutCapabilityOrOnAnotherEnvironment() = runBlocking<Unit> {
        Fixture(capabilities = "").use { f ->
            f.connect()
            assertTrue(runCatching { f.client.moveThreadWorkspace("env", "t", ThreadWorkspaceTarget.Scratch) }.exceptionOrNull() is ThreadWorkspaceRefused)
            assertTrue(runCatching { f.client.adoptHandoff("other", "t") }.isFailure)
            assertTrue(f.calls.isEmpty())
        }
    }

    @Test fun aRejectedMoveShowsTheServerReasonAndKeepsTheSession() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            f.reply = { null }
            val error = runCatching { f.client.moveThreadWorkspace("env", "t", ThreadWorkspaceTarget.Project("p2")) }.exceptionOrNull()
            assertTrue(error is ThreadWorkspaceRefused)
            assertEquals("Thread has unfinished work", error?.message)
            val adopt = runCatching { f.client.adoptHandoff("env", "t") }.exceptionOrNull()
            assertTrue(adopt is ThreadHandoffRefused)
            assertEquals(1, f.calls("threads.moveWorkspace").size)
            assertEquals(1, f.calls("threadHandoff.adopt").size)
            assertEquals(ConnectionStatus.Connected, f.client.state.value.connection)
        }
    }

    @Test fun aMoveThatHappenedButFailedAfterwardsIsNotARefusal() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            val reason = "The thread moved, but its scheduled tasks could not be updated. Retry the move."
            f.failure = """[{"_tag":"Fail","error":{"_tag":"OrchestrationDispatchCommandError","message":"$reason"}}]"""
            f.reply = { null }
            val error = runCatching { f.client.moveThreadWorkspace("env", "t", ThreadWorkspaceTarget.Scratch) }.exceptionOrNull()
            assertTrue(error is ThreadWorkspacePartiallyMoved)
            assertEquals(reason, error?.message)
            assertEquals(1, f.calls("threads.moveWorkspace").size)
            assertEquals(ConnectionStatus.Connected, f.client.state.value.connection)
        }
    }

    @Test fun defectsAndUnknownFailuresAreUncertainNotRefusals() = runBlocking<Unit> {
        val causes = listOf("""[{"_tag":"Die","defect":"boom"}]""", """[{"_tag":"Fail","error":{"_tag":"SomethingNew","message":"No"}}]""", """[{"_tag":"Fail","error":"text"}]""")
        for (cause in causes) for (adopt in listOf(false, true)) {
            Fixture().use { f ->
                f.connect()
                f.failure = cause
                f.reply = { null }
                val error = runCatching {
                    if (adopt) f.client.adoptHandoff("env", "t") else f.client.moveThreadWorkspace("env", "t", ThreadWorkspaceTarget.Scratch)
                }.exceptionOrNull()
                assertTrue("$cause adopt=$adopt: $error", error is UncertainOutcomeException)
                assertEquals(1, f.calls.size)
            }
        }
    }

    @Test fun anUnansweredMoveIsUncertainAndNeverResent() = runBlocking<Unit> {
        Fixture(requestTimeoutMillis = 2_000).use { f ->
            f.connect()
            f.reply = { Fixture.SILENT }
            val error = runCatching { f.client.moveThreadWorkspace("env", "t", ThreadWorkspaceTarget.Scratch) }.exceptionOrNull()
            assertTrue(error is UncertainOutcomeException)
            assertEquals(1, f.calls("threads.moveWorkspace").size)
        }
    }

    @Test fun adoptSendsOnceWithoutACapability() = runBlocking<Unit> {
        Fixture(capabilities = "").use { f ->
            f.connect()
            f.client.adoptHandoff("env", "thread:import:a")
            assertEquals(listOf(json("""{"threadId":"thread:import:a"}""")), f.calls("threadHandoff.adopt"))
        }
    }

    @Test fun folderCheckReadsMetadataAndFailsWithoutBlaming() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            assertTrue(f.client.checkWorkspacePath("env", "/w"))
            f.reply = { if (it == "filesystem.getMetadata") """{"entries":[null]}""" else "{}" }
            assertFalse(f.client.checkWorkspacePath("env", "/w"))
            f.reply = { null }
            assertTrue("A failed check throws, never reads as missing", runCatching { f.client.checkWorkspacePath("env", "/w") }.isFailure)
            assertEquals(listOf(json("""{"paths":["/w"]}""")), f.calls("filesystem.getMetadata").distinct())
            assertEquals(ConnectionStatus.Connected, f.client.state.value.connection)
        }
    }
}
