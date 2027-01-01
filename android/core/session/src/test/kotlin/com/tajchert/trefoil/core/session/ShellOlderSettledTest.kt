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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

class ShellOlderSettledTest {
    @get:Rule val timeout: Timeout = Timeout.seconds(120)
    private fun obj(text: String) = Json.parseToJsonElement(text).jsonObject
    private val cut = "2026-11-01T00:00:00Z"

    @Test fun slimShellNeedsBothLiteralCapabilities() {
        assertTrue(slimShellSupported(obj("""{"shellThreadFamilies":true,"shellOlderSettled":true,"wsAckWindow":8}""")))
        assertFalse(slimShellSupported(obj("""{"shellOlderSettled":true}""")))
        assertFalse(slimShellSupported(obj("""{"shellThreadFamilies":true,"shellOlderSettled":"true"}""")))
        assertFalse(slimShellSupported(obj("""{"shellThreadFamilies":1,"shellOlderSettled":true}""")))
        assertFalse(slimShellSupported(null))
        assertEquals(false, shellSubscribeInput(null)["omitOlderSettled"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(true, shellSubscribeInput(null, slim = true)["omitOlderSettled"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(true, shellSubscribeInput(7, slim = true)["omitIdleSubagents"]?.jsonPrimitive?.booleanOrNull)
    }

    @Test fun cutParsesCountsAndRejectsMalformedSnapshots() {
        val older = olderSettledCut(obj("""{"olderSettled":{"before":"$cut","asOfSequence":4,"counts":[{"projectId":"p","count":3},{"projectId":"q","count":0},{"count":2},{"projectId":"r","count":"9"}]}}"""))!!
        assertEquals(cut, older.before)
        assertEquals(mapOf("p" to 3), older.counts)
        assertNull(olderSettledCut(obj("""{"olderSettled":{"before":"yesterday","counts":[]}}""")))
        assertNull(olderSettledCut(obj("""{"threads":[]}""")))
    }

    @Test fun pageInputsFollowTheScopeFrontier() {
        val first = olderSettledPageInput(OlderSettledCursor(cut, olderSettledMillis(cut)!!), "p")
        assertEquals(cut, first["before"]!!.jsonObject["settledAt"]!!.jsonPrimitive.content)
        assertNull(first["before"]!!.jsonObject["threadId"])
        assertEquals(listOf("p"), first["projectIds"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(OLDER_SETTLED_PAGE_SIZE, first["limit"]!!.jsonPrimitive.int)
        val next = olderSettledPageInput(OlderSettledCursor(cut, 0, "t-9"), null)
        assertEquals("t-9", next["before"]!!.jsonObject["threadId"]!!.jsonPrimitive.content)
        assertNull(next["projectIds"])
        assertEquals(0, olderSettledCountInput(cut)["limit"]!!.jsonPrimitive.int)
        assertEquals("t", threadFamilyInput("t")["threadId"]!!.jsonPrimitive.content)
    }

    @Test fun compactRepliesExpandTheirIdTable() {
        val reply = expandShellReply(obj("""{"snapshotSequence":9,"ids":["t-old","p"],"threads":[{"id":0,"projectId":1,"title":"Old"}],"counts":[{"projectId":1,"count":3}]}"""))
        assertEquals("t-old", reply["threads"]!!.jsonArray[0].jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals(9L, reply.replySequence())
        assertFalse("ids" in reply)
        val plain = obj("""{"snapshotSequence":2,"threads":[]}""")
        assertSame(plain, expandShellReply(plain))
    }

    @Test fun pagesAdvanceTheFrontierAndEndOnAShortPage() {
        val older = OlderSettledThreads(cut, olderSettledMillis(cut)!!, mapOf("p" to 30))
        val full = (0 until OLDER_SETTLED_PAGE_SIZE).map { ThreadSummary("t-$it", "p", "t", settledOverride = "settled", settledAt = "2026-10-01T00:00:00Z") }
        val paged = older.withPage("p", full)
        assertEquals("t-24", paged.frontier("p")!!.threadId)
        assertEquals(5, paged.unloaded("p", full))
        val done = paged.withPage("p", full.take(5))
        assertNull(done.frontier("p"))
        assertEquals(30, done.pages["p"]!!.loaded)
        assertFalse(done.canLoadMore("p", full))
        assertEquals(OlderSettledStatus.Loading, older.withStatus(null, OlderSettledStatus.Loading).pages[null]!!.status)
        assertEquals(cut, older.withStatus(null, OlderSettledStatus.Loading).frontier(null)!!.settledAt)
        // A page in flight when the connection drops can be asked for again; read pages stay with their rows.
        val idle = paged.withStatus("p", OlderSettledStatus.Loading).idle()
        assertEquals(OlderSettledStatus.Ready, idle.pages["p"]!!.status)
        assertEquals("t-24", idle.frontier("p")!!.threadId)
    }

    @Test fun extraRowsListBehindTheShellAndDropAfterRemoval() {
        val extras = ShellExtraRows()
        val shell = listOf(ThreadSummary("a", "p", "shell a"))
        assertTrue(extras.add(listOf(ThreadSummary("a", "p", "stale a"), ThreadSummary("b", "p", "b")), readSequence = 5))
        assertEquals(listOf("shell a", "b"), extras.merge(shell).map { it.title })
        assertFalse(extras.add(listOf(ThreadSummary("b", "p", "b")), readSequence = 5))
        extras.removed("b", sequence = 6)
        assertEquals(listOf("a"), extras.merge(shell).map { it.id })
        // A read that started before the removal brings nothing back; a later one does.
        assertFalse(extras.add(listOf(ThreadSummary("b", "p", "b")), readSequence = 5))
        assertTrue(extras.add(listOf(ThreadSummary("b", "p", "b")), readSequence = 7))
        extras.clear()
        assertTrue(extras.isEmpty)
    }

    @Test fun slimServerOptsInPagesOlderThreadsAndReadsFamilies() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = T3Client(scope)
        val server = MockWebServer()
        val shells = Channel<Pair<WebSocket, String>>(Channel.UNLIMITED)
        val acks = Channel<String>(Channel.UNLIMITED)
        val reads = Channel<Triple<WebSocket, String, JsonObject>>(Channel.UNLIMITED)
        val families = Channel<Triple<WebSocket, String, JsonObject>>(Channel.UNLIMITED)
        val shellPayload = java.util.concurrent.atomic.AtomicReference(JsonObject(emptyMap()))
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/.well-known/t3/environment" -> json("""{"environmentId":"env","orchestrationProtocolVersion":2,"capabilities":{"shellThreadFamilies":true,"shellOlderSettled":true}}""")
                request.path == "/api/auth/session" -> json("""{"authenticated":true,"permissions":["orchestration:read","orchestration:operate"]}""")
                request.path.orEmpty().startsWith("/api/auth/websocket-ticket") -> json("""{"ticket":"fixture"}""")
                request.path.orEmpty().startsWith("/ws?") -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val frame = EffectRpc.decode(text).single()
                        val id = frame.string("id")
                        if (frame.string("_tag") == "Ack") { acks.trySend(frame.string("requestId")); return }
                        if (frame.string("_tag") != "Request") return
                        when (frame.string("tag")) {
                            "subscribeServerConfig" -> webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[{"version":1,"type":"snapshot","config":{"providers":[]}}]}""")
                            "orchestration.subscribeShell" -> { shellPayload.set(frame.obj("payload")); shells.trySend(webSocket to id) }
                            "orchestration.getOlderSettledThreads" -> {
                                val payload = frame.obj("payload")
                                if (payload["limit"]?.jsonPrimitive?.int == 0) webSocket.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Success","value":{"snapshotSequence":12,"threads":[],"counts":[{"projectId":"p","count":2}]}}}""")
                                else reads.trySend(Triple(webSocket, id, payload))
                            }
                            "orchestration.getThreadFamily" -> families.trySend(Triple(webSocket, id, frame.obj("payload")))
                            else -> Unit
                        }
                    }
                })
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        try {
            client.connect(SavedEnvironment("env", "Fixture", server.url("/").toString(), "fixture-token"))
            val shell = withTimeout(30_000) { shells.receive() }
            assertEquals(true, shellPayload.get()["omitOlderSettled"]?.jsonPrimitive?.booleanOrNull)
            assertEquals(true, shellPayload.get()["omitIdleSubagents"]?.jsonPrimitive?.booleanOrNull)
            suspend fun chunk(values: String) {
                shell.first.send("""{"_tag":"Chunk","requestId":"${shell.second}","values":[$values]}""")
                withTimeout(30_000) { while (acks.receive() != shell.second) {} }
            }
            chunk("""{"kind":"snapshot","snapshot":{"snapshotSequence":10,"projects":[{"id":"p","title":"Project"}],"threads":[{"id":"recent","projectId":"p","title":"Recent","settledOverride":"settled","settledAt":"2026-11-05T00:00:00Z"}],
                "olderSettled":{"before":"$cut","asOfSequence":10,"counts":[{"projectId":"p","count":3}]}}}, {"kind":"synchronized"}""")
            withTimeout(30_000) { while (client.state.value.olderSettled == null) delay(10) }
            assertEquals(mapOf("p" to 3), client.state.value.olderSettled!!.counts)

            val load = launch { client.loadOlderSettledThreads("p") }
            val (socket, id, payload) = withTimeout(30_000) { reads.receive() }
            assertEquals(OlderSettledStatus.Loading, client.state.value.olderSettled!!.pages["p"]!!.status)
            assertEquals(cut, payload["before"]!!.jsonObject["settledAt"]!!.jsonPrimitive.content)
            assertEquals(listOf("p"), payload["projectIds"]!!.jsonArray.map { it.jsonPrimitive.content })
            val olderRows = (1..3).joinToString(",") { """{"id":"old-$it","projectId":"p","title":"Old $it","settledOverride":"settled","settledAt":"2026-10-0${it}T00:00:00Z"}""" }
            socket.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Success","value":{"snapshotSequence":11,"threads":[$olderRows],"counts":[{"projectId":"p","count":3}]}}}""")
            load.join()
            val loaded = client.state.value
            assertEquals(setOf("recent", "old-1", "old-2", "old-3"), loaded.threads.map { it.id }.toSet())
            assertNull(loaded.olderSettled!!.frontier("p"))
            assertEquals(0, loaded.olderSettled!!.unloaded("p", loaded.threads))

            // A removal delta drops the on-demand row; the counts are read again afterwards.
            chunk("""{"kind":"thread.removed","sequence":12,"location":"active","threadId":"old-2"}""")
            assertFalse(client.state.value.threads.any { it.id == "old-2" })
            withTimeout(30_000) { while (client.state.value.olderSettled!!.counts["p"] != 2) delay(20) }
            assertEquals("The cache follows a changed count", mapOf("p" to 2), client.shellCacheEntry("env")!!.olderSettled!!.counts)

            // Selecting a thread the slim shell left out reads its family once and lists the rows.
            client.selectThread("child")
            val (familySocket, familyId, familyPayload) = withTimeout(30_000) { families.receive() }
            assertEquals("child", familyPayload["threadId"]!!.jsonPrimitive.content)
            assertEquals("Not complete while the read is in flight", emptySet<String>(), client.state.value.familiesRead)
            familySocket.send("""{"_tag":"Exit","requestId":"$familyId","exit":{"_tag":"Success","value":{"snapshotSequence":13,"threads":[{"id":"child","projectId":"p","title":"Child","lineage":{"parentThreadId":"recent","relationshipToParent":"subagent","rootThreadId":"recent"}}]}}}""")
            val withChild = withTimeout(30_000) { client.state.first { state -> state.threads.any { it.id == "child" } } }
            assertEquals("Marked read in the update that lists the rows", setOf("child"), withChild.familiesRead)

            // A notification for an omitted thread (an older settled one) opens it once its family confirms it.
            val opening = async { client.selectThreadIn("env", "ancient") }
            val (openSocket, openId, openPayload) = withTimeout(30_000) { families.receive() }
            assertEquals("ancient", openPayload["threadId"]!!.jsonPrimitive.content)
            openSocket.send("""{"_tag":"Exit","requestId":"$openId","exit":{"_tag":"Success","value":{"snapshotSequence":14,"threads":[{"id":"ancient","projectId":"p","title":"Ancient","settledOverride":"settled","settledAt":"2026-01-01T00:00:00Z"}]}}}""")
            assertTrue(withTimeout(30_000) { opening.await() })
            assertEquals("ancient", client.state.value.selectedThreadId)
            // One the server does not know stays closed.
            val missing = async { client.selectThreadIn("env", "gone") }
            val (goneSocket, goneId, _) = withTimeout(30_000) { families.receive() }
            goneSocket.send("""{"_tag":"Exit","requestId":"$goneId","exit":{"_tag":"Success","value":{"snapshotSequence":14,"threads":[]}}}""")
            assertFalse(withTimeout(30_000) { missing.await() })
            assertEquals("ancient", client.state.value.selectedThreadId)
            assertEquals(setOf("child", "ancient"), client.state.value.familiesRead)

            // A new snapshot starts over: the open thread's family is read again even though the snapshot lists it.
            chunk("""{"kind":"snapshot","snapshot":{"snapshotSequence":20,"projects":[{"id":"p","title":"Project"}],"threads":[{"id":"ancient","projectId":"p","title":"Ancient"}],
                "olderSettled":{"before":"$cut","asOfSequence":20,"counts":[]}}}, {"kind":"synchronized"}""")
            val (againSocket, againId, againPayload) = withTimeout(30_000) { families.receive() }
            assertEquals("ancient", againPayload["threadId"]!!.jsonPrimitive.content)
            assertEquals(emptySet<String>(), client.state.value.familiesRead)
            againSocket.send("""{"_tag":"Exit","requestId":"$againId","exit":{"_tag":"Success","value":{"snapshotSequence":20,"threads":[{"id":"ancient","projectId":"p","title":"Ancient"}]}}}""")
            withTimeout(30_000) { client.state.first { it.familiesRead == setOf("ancient") } }

            // On-demand rows are never handed to the on-device cache; this server does not name its build, so there is no cursor either.
            val cached = client.shellCacheEntry("env")!!
            assertTrue(cached.threads.none { it.id.startsWith("old-") || it.id == "child" })
            assertNull(cached.cursor)
            assertEquals(CachedOlderSettled(cut, emptyMap()), cached.olderSettled)
        } finally {
            client.close(); scope.cancel(); server.shutdown()
        }
    }

    /** A slim server whose shell and family replies the test sends itself. */
    private class SlimServer : okhttp3.mockwebserver.Dispatcher() {
        val shells = Channel<Pair<WebSocket, String>>(Channel.UNLIMITED)
        val families = Channel<Pair<WebSocket, String>>(Channel.UNLIMITED)
        private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
        override fun dispatch(request: RecordedRequest): MockResponse = when {
            request.path == "/.well-known/t3/environment" -> json("""{"environmentId":"env","orchestrationProtocolVersion":2,"capabilities":{"shellThreadFamilies":true,"shellOlderSettled":true}}""")
            request.path == "/api/auth/session" -> json("""{"authenticated":true,"permissions":["orchestration:read","orchestration:operate"]}""")
            request.path.orEmpty().startsWith("/api/auth/websocket-ticket") -> json("""{"ticket":"fixture"}""")
            request.path.orEmpty().startsWith("/ws?") -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val frame = EffectRpc.decode(text).single()
                    if (frame.string("_tag") != "Request") return
                    val id = frame.string("id")
                    when (frame.string("tag")) {
                        "subscribeServerConfig" -> webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[{"version":1,"type":"snapshot","config":{"providers":[]}}]}""")
                        "orchestration.subscribeShell" -> shells.trySend(webSocket to id)
                        "orchestration.getThreadFamily" -> families.trySend(webSocket to id)
                        else -> Unit
                    }
                }
            })
            else -> MockResponse().setResponseCode(404)
        }
        suspend fun family() = withTimeout(30_000) { families.receive() }
        fun fail(read: Pair<WebSocket, String>) { read.first.send("""{"_tag":"Exit","requestId":"${read.second}","exit":{"_tag":"Failure","cause":[{"_tag":"Fail","error":{"_tag":"Busy","message":"busy"}}]}}""") }
        fun answer(read: Pair<WebSocket, String>, id: String) { read.first.send("""{"_tag":"Exit","requestId":"${read.second}","exit":{"_tag":"Success","value":{"snapshotSequence":11,"threads":[{"id":"$id","projectId":"p","title":"T"}]}}}""") }
    }
    /** Connects to a slim shell that lists `open` and does not say where it cut. */
    private fun onSlimShell(test: suspend CoroutineScope.(T3Client, SlimServer) -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = T3Client(scope)
        val slim = SlimServer()
        val server = MockWebServer().apply { dispatcher = slim; start() }
        try {
            client.connect(SavedEnvironment("env", "Fixture", server.url("/").toString(), "fixture-token"))
            val (socket, id) = withTimeout(30_000) { slim.shells.receive() }
            socket.send("""{"_tag":"Chunk","requestId":"$id","values":[{"kind":"snapshot","snapshot":{"snapshotSequence":10,"projects":[{"id":"p","title":"Project"}],"threads":[{"id":"open","projectId":"p","title":"Open"}]}}, {"kind":"synchronized"}]}""")
            withTimeout(30_000) { client.state.first { it.shellLive } }
            test(client, slim)
        } finally { client.close(); scope.cancel(); server.shutdown() }
    }

    @Test fun aSlimShellWithoutACutStillNeedsTheFamilyRead() = onSlimShell { client, slim ->
        assertNull(client.state.value.olderSettled)
        assertEquals("Slim, nothing read yet", emptySet<String>(), client.state.value.familiesRead)
        client.selectThread("open")
        slim.answer(slim.family(), "open")
        withTimeout(30_000) { client.state.first { it.familiesRead == setOf("open") } }
    }

    @Test fun aFailedFamilyReadOfTheOpenThreadIsTriedOnceMoreAndAgainWhenItIsReopened() = onSlimShell { client, slim ->
        client.selectThread("open")
        slim.fail(slim.family())
        slim.fail(slim.family())
        assertNull("No loop", withTimeoutOrNull(FAMILY_RETRY_MS * 2) { slim.families.receive() })
        assertEquals(emptySet<String>(), client.state.value.familiesRead)
        client.selectThread("open")
        slim.answer(slim.family(), "open")
        withTimeout(30_000) { client.state.first { it.familiesRead == setOf("open") } }
        client.selectThread("open")
        assertNull("Read once it succeeded", withTimeoutOrNull(500) { slim.families.receive() })
    }

    @Test fun aFailedReadNeverUndoesOneThatFinishedMeanwhile() = onSlimShell { client, slim ->
        client.selectThread("child")
        val first = slim.family()
        val opening = async { client.selectThreadIn("env", "child") }
        slim.answer(slim.family(), "child")
        assertTrue(withTimeout(30_000) { opening.await() })
        assertEquals(setOf("child"), client.state.value.familiesRead)
        slim.fail(first)
        assertNull("Nothing left to read", withTimeoutOrNull(FAMILY_RETRY_MS * 2) { slim.families.receive() })
        assertEquals(setOf("child"), client.state.value.familiesRead)
    }

    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
}
