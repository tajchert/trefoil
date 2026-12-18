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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Server history paging of the selected thread: `/bounded` refetches, `/history` pages and their failure rules. */
class ThreadHistorySessionTest {
    private class Fixture(val snapshotCursor: String = "c-1", refreshMillis: Long = THREAD_REFRESH_INTERVAL_MS) : AutoCloseable {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = T3Client(scope, maxFrameChars = 16_384, threadRefreshIntervalMillis = refreshMillis)
        val server = MockWebServer()
        val historyRequests = CopyOnWriteArrayList<RecordedRequest>()
        val boundedRequests = AtomicInteger()
        val projectionRpcs = AtomicInteger()
        @Volatile var subscribePayload: JsonObject? = null
        @Volatile var threadSocket: Pair<WebSocket, String>? = null
        @Volatile var boundedRoute = true
        /** Serves `bounded-snapshot-compact.json` (the payload opt-ins' wire form) on `/bounded` and the stream. */
        @Volatile var compact = false
        /** When set, `/bounded` answers with this `ETag`, and a 304 when `If-None-Match` carries it. */
        @Volatile var etag: String? = null
        val boundedLog = CopyOnWriteArrayList<RecordedRequest>()
        /** When set, `/bounded` answers 200 with this body instead of [window]. */
        @Volatile var boundedBody: ((RecordedRequest) -> JsonObject)? = null
        /** The projection RPC answers with more than the client's frame limit. */
        @Volatile var bigRpc = false
        @Volatile var history: (String) -> MockResponse = { json(IssueWireTest.fixture("history-page.json").toString()) }
        /** When set, a history request waits for it before answering. */
        @Volatile var gate: CountDownLatch? = null
        val historyArrived = CountDownLatch(1)

        init {
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return when {
                        path == "/.well-known/t3/environment" -> json("""{"environmentId":"env","orchestrationProtocolVersion":2}""")
                        path == "/api/auth/session" -> json("""{"authenticated":true,"permissions":["orchestration:read","orchestration:operate"]}""")
                        path == "/api/auth/websocket-ticket/rpc" -> json("""{"ticket":"rpc"}""")
                        path.startsWith("/api/orchestration/threads/$THREAD/bounded") -> {
                            boundedRequests.incrementAndGet()
                            boundedLog += request
                            val tag = etag
                            when {
                                !boundedRoute -> MockResponse().setResponseCode(404)
                                tag != null && request.getHeader("If-None-Match") == tag -> MockResponse().setResponseCode(304).setHeader("ETag", tag)
                                else -> json((boundedBody?.invoke(request) ?: window()).toString()).apply { tag?.let { setHeader("ETag", it) } }
                            }
                        }
                        path.startsWith("/api/orchestration/threads/$THREAD/history") -> {
                            historyRequests += request
                            historyArrived.countDown()
                            gate?.await(30, TimeUnit.SECONDS)
                            history(request.requestUrl!!.queryParameter("cursor")!!)
                        }
                        path.startsWith("/ws?") -> MockResponse().withWebSocketUpgrade(socket())
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            server.start()
        }

        private fun socket() = object : WebSocketListener() {
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val frame = EffectRpc.decode(text).single()
                if (frame.string("_tag") != "Request") return
                val id = frame.string("id")
                when (frame.string("tag")) {
                    "server.getConfig" -> complete(webSocket, id, CONFIG)
                    "subscribeServerConfig" -> chunk(webSocket, id, """{"version":1,"type":"snapshot","config":$CONFIG}""")
                    "orchestration.subscribeShell" -> chunk(webSocket, id, """{"kind":"snapshot","snapshot":{"snapshotSequence":10,"projects":[{"id":"project-fixture","title":"P","workspaceRoot":"/w"}],"threads":[{"id":"$THREAD","projectId":"project-fixture","title":"Fixture thread"}]}},{"kind":"synchronized"}""")
                    "orchestration.subscribeThread" -> {
                        subscribePayload = frame.obj("payload")
                        threadSocket = webSocket to id
                        chunk(webSocket, id, "${snapshot(window())},{\"kind\":\"synchronized\"}")
                    }
                    "orchestration.getThreadProjection" -> {
                        projectionRpcs.incrementAndGet()
                        val projection = bounded(snapshotCursor).obj("projection")
                        complete(webSocket, id, (if (bigRpc) JsonObject(projection + ("pad" to JsonPrimitive("a".repeat(20_000)))) else projection).toString())
                    }
                }
            }
        }

        suspend fun open() {
            client.connect(SavedEnvironment("env", "Fixture", server.url("/").toString(), "bearer-secret"))
            withTimeout(30_000) { client.state.first { it.canWriteThreads } }
            client.selectThread(THREAD)
            withTimeout(30_000) { client.state.first { it.selectedThreadId == THREAD && it.canWrite && it.threadHistory.threadId == THREAD } }
        }

        /** Pushes a new subscription snapshot, as after a server-side window slide. */
        fun pushSnapshot(body: JsonObject) { val (ws, id) = threadSocket!!; chunk(ws, id, snapshot(body)) }
        /** A new event (past the bounded fixture's `snapshotSequence` 42) that this client cannot apply locally, so it refetches. */
        private val eventSequence = AtomicInteger(100)
        fun pushEvent() { val (ws, id) = threadSocket!!; chunk(ws, id, """{"kind":"event","sequence":${eventSequence.incrementAndGet()},"event":{"type":"thread.updated"}}""") }

        override fun close() { gate?.countDown(); client.close(); scope.cancel(); server.shutdown() }
        fun window(): JsonObject = if (compact) JsonObject(IssueWireTest.fixture("bounded-snapshot-compact.json") + ("historyCursor" to JsonPrimitive(snapshotCursor))) else bounded(snapshotCursor)

        companion object {
            const val THREAD = "thread-fixture"
            const val CONFIG = """{"providers":[],"environment":{"capabilities":{}},"settings":{}}"""
            fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
            fun complete(ws: WebSocket, id: String, value: String) { ws.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Success","value":$value}}""") }
            fun chunk(ws: WebSocket, id: String, value: String) { ws.send("""{"_tag":"Chunk","requestId":"$id","values":[$value]}""") }
            fun bounded(cursor: String?): JsonObject = JsonObject(IssueWireTest.fixture("bounded-snapshot.json") + ("historyCursor" to JsonPrimitive(cursor)))
            /** A window that slid past the fixture's rows: it holds only [indices]. */
            fun slid(cursor: String, indices: List<Int>): JsonObject {
                val body = bounded(cursor)
                val rows = indices.mapIndexed { position, index -> JsonObject(row(index) + ("position" to JsonPrimitive(position))) }
                val projection = JsonObject(body.obj("projection") + mapOf("visibleTurnItems" to JsonArray(rows), "turnItems" to JsonArray(rows.map { it.obj("item") })))
                return JsonObject(body + ("projection" to projection))
            }
            fun snapshot(body: JsonObject) = buildJsonObject {
                put("kind", "snapshot"); put("projection", body.obj("projection"))
                put("historyCursor", body["historyCursor"]!!); put("hasMoreHistory", body["hasMoreHistory"]!!)
                body["ids"]?.let { put("ids", it) }; body["turnItemsOmitLocalVisible"]?.let { put("turnItemsOmitLocalVisible", it) }
            }.toString()
            fun row(index: Int, type: String = "assistant_message", intent: String? = null) = buildJsonObject {
                put("position", index); put("visibility", "local"); put("sourceThreadId", THREAD); put("sourceItemId", "item-$index")
                put("item", buildJsonObject {
                    put("id", "item-$index"); put("type", type); put("threadId", THREAD); put("messageId", "message-$index")
                    put("text", "Fixture $index"); put("status", "completed"); intent?.let { put("inputIntent", it) }
                })
            }
            fun page(rows: List<JsonObject>, next: String?, more: Boolean) = json(buildJsonObject {
                put("snapshotSequence", 42); put("items", JsonArray(rows)); put("nextCursor", next); put("hasMoreHistory", more)
            }.toString())
            /** [body] with every row's message text deduped away and no message record to restore it from. */
            fun blanked(body: JsonObject): JsonObject {
                val projection = body.obj("projection")
                val rows = (projection["visibleTurnItems"] as JsonArray).map { row ->
                    val item = (row as JsonObject).obj("item")
                    JsonObject(row + ("item" to JsonObject(item + mapOf("text" to JsonPrimitive(""), "textOmitted" to JsonPrimitive(true)))))
                }
                return JsonObject(body + ("projection" to JsonObject(projection + mapOf("visibleTurnItems" to JsonArray(rows), "turnItems" to JsonArray(rows.map { it.obj("item") }), "messages" to JsonArray(emptyList())))))
            }
            fun error(status: Int, body: String) = MockResponse().setResponseCode(status).setHeader("Content-Type", "application/json").setBody(body)
        }
    }

    private fun ids(state: ClientState) = state.messages.map { it.id }

    @Test fun subscribesWithTheBoundedSnapshotOptInAndReadsItsCursor() = runBlocking<Unit> {
        Fixture().use { f ->
            f.open()
            assertEquals(JsonPrimitive(true), f.subscribePayload!!["acceptBoundedSnapshot"])
            val history = withTimeout(30_000) { f.client.state.first { it.threadHistory.hasMore } }.threadHistory
            assertTrue(history.supported)
            assertEquals(HistoryLoadState.Idle, history.load)
            assertEquals(listOf("message-3", "message-4"), ids(f.client.state.value))
        }
    }

    @Test fun appliesEventsAndTextDeltasLocallyAndRefetchesWhatDoesNotFit() = runBlocking<Unit> {
        Fixture().use { f ->
            f.open()
            assertEquals(JsonPrimitive(true), f.subscribePayload!!["acceptTextDeltas"])
            val (ws, id) = f.threadSocket!!
            val before = f.boundedRequests.get()
            // A sequenced snapshot (the fixture's own carries none) enables local application from sequence 42.
            val body = Fixture.bounded("c-1")
            Fixture.chunk(ws, id, buildJsonObject {
                put("kind", "snapshot"); put("snapshotSequence", 42); put("latestLocalTurnOrdinal", 5); put("projection", body.obj("projection"))
                put("historyCursor", "c-1"); put("hasMoreHistory", true)
            }.toString())
            val streaming = """{"id":"item-5","type":"assistant_message","threadId":"${Fixture.THREAD}","runId":null,"nodeId":null,"messageId":"message-5","text":"Hel","ordinal":6,"status":"running","streaming":true}"""
            Fixture.chunk(ws, id, """{"kind":"event","sequence":43,"event":{"type":"turn-item.updated","threadId":"${Fixture.THREAD}","occurredAt":"2026-01-02T00:00:00Z","payload":$streaming}}""")
            Fixture.chunk(ws, id, """{"kind":"text-delta","sequence":44,"target":"turn-item","id":"item-5","offset":3,"chunk":"lo","occurredAt":"2026-01-02T00:00:01Z"}""")
            val shown = withTimeout(30_000) { f.client.state.first { s -> s.messages.any { it.id == "message-5" && it.text == "Hello" } } }
            assertEquals(listOf("message-3", "message-4", "message-5"), ids(shown))
            assertTrue(shown.canWrite)
            assertEquals(before, f.boundedRequests.get())
            // A delta whose offset does not match the local text falls back to the bounded refetch.
            Fixture.chunk(ws, id, """{"kind":"text-delta","sequence":45,"target":"turn-item","id":"item-5","offset":99,"chunk":"?","occurredAt":"2026-01-02T00:00:02Z"}""")
            withTimeout(30_000) { while (f.boundedRequests.get() == before) delay(10) }
            withTimeout(30_000) { f.client.state.first { it.canWrite && ids(it) == listOf("message-3", "message-4") } }
        }
    }

    @Test fun backgroundKeepsApplyingTheStreamAndShowsItsRowsOnReturn() = runBlocking<Unit> {
        Fixture().use { f ->
            f.open()
            f.client.setAppForeground(true)
            val (ws, id) = f.threadSocket!!
            val before = f.boundedRequests.get()
            val body = Fixture.bounded("c-1")
            Fixture.chunk(ws, id, buildJsonObject {
                put("kind", "snapshot"); put("snapshotSequence", 42); put("latestLocalTurnOrdinal", 5); put("projection", body.obj("projection"))
                put("historyCursor", "c-1"); put("hasMoreHistory", true)
            }.toString())
            val streaming = """{"id":"item-5","type":"assistant_message","threadId":"${Fixture.THREAD}","runId":null,"nodeId":null,"messageId":"message-5","text":"Hel","ordinal":6,"status":"running","streaming":true}"""
            Fixture.chunk(ws, id, """{"kind":"event","sequence":43,"event":{"type":"turn-item.updated","threadId":"${Fixture.THREAD}","occurredAt":"2026-01-02T00:00:00Z","payload":$streaming}}""")
            withTimeout(30_000) { f.client.state.first { s -> s.messages.any { it.id == "message-5" && it.text == "Hel" } } }
            f.client.setAppForeground(false)
            // In the background each delta still applies (the next one's offset depends on it), but no rows are derived.
            Fixture.chunk(ws, id, """{"kind":"text-delta","sequence":44,"target":"turn-item","id":"item-5","offset":3,"chunk":"lo","occurredAt":"2026-01-02T00:00:01Z"}""")
            Fixture.chunk(ws, id, """{"kind":"text-delta","sequence":45,"target":"turn-item","id":"item-5","offset":5,"chunk":"!","occurredAt":"2026-01-02T00:00:02Z"}""")
            delay(300)
            assertEquals("Hel", f.client.state.value.messages.single { it.id == "message-5" }.text)
            assertEquals("Applied locally, no refetch", before, f.boundedRequests.get())
            f.client.setAppForeground(true)
            withTimeout(30_000) { f.client.state.first { s -> s.messages.any { it.id == "message-5" && it.text == "Hello!" } } }
            assertEquals(before, f.boundedRequests.get())
        }
    }

    @Test fun aDisconnectShowsAndCachesWhatTheStreamAppliedInTheBackground() = runBlocking<Unit> {
        Fixture().use { f ->
            f.open()
            f.client.setAppForeground(true)
            val (ws, id) = f.threadSocket!!
            val body = Fixture.bounded("c-1")
            Fixture.chunk(ws, id, buildJsonObject {
                put("kind", "snapshot"); put("snapshotSequence", 42); put("latestLocalTurnOrdinal", 5); put("projection", body.obj("projection"))
                put("historyCursor", "c-1"); put("hasMoreHistory", true)
            }.toString())
            val streaming = """{"id":"item-5","type":"assistant_message","threadId":"${Fixture.THREAD}","runId":null,"nodeId":null,"messageId":"message-5","text":"Hel","ordinal":6,"status":"running","streaming":true}"""
            Fixture.chunk(ws, id, """{"kind":"event","sequence":43,"event":{"type":"turn-item.updated","threadId":"${Fixture.THREAD}","occurredAt":"2026-01-02T00:00:00Z","payload":$streaming}}""")
            withTimeout(30_000) { f.client.state.first { s -> s.messages.any { it.id == "message-5" } } }
            f.client.setAppForeground(false)
            Fixture.chunk(ws, id, """{"kind":"text-delta","sequence":44,"target":"turn-item","id":"item-5","offset":3,"chunk":"lo","occurredAt":"2026-01-02T00:00:01Z"}""")
            delay(300)
            assertEquals("Hel", f.client.state.value.messages.single { it.id == "message-5" }.text)
            f.client.disconnect()
            assertEquals("Hello", f.client.state.value.messages.single { it.id == "message-5" }.text)
        }
    }

    @Test fun secondFailedTextDeltaResubscribesWithoutTextDeltas() = runBlocking<Unit> {
        Fixture().use { f ->
            f.open()
            assertEquals(JsonPrimitive(true), f.subscribePayload!!["acceptTextDeltas"])
            val (ws, id) = f.threadSocket!!
            val body = Fixture.bounded("c-1")
            // T3 dd264fcb MAX_TEXT_DELTA_RESYNCS: each round is a sequenced snapshot, a streaming item and a delta that does not fit.
            for ((round, base) in listOf(42, 50).withIndex()) {
                val before = f.boundedRequests.get()
                Fixture.chunk(ws, id, buildJsonObject {
                    put("kind", "snapshot"); put("snapshotSequence", base); put("latestLocalTurnOrdinal", 5); put("projection", body.obj("projection"))
                    put("historyCursor", "c-1"); put("hasMoreHistory", true)
                }.toString())
                val streaming = """{"id":"item-5","type":"assistant_message","threadId":"${Fixture.THREAD}","runId":null,"nodeId":null,"messageId":"message-5","text":"Hel","ordinal":6,"status":"running","streaming":true}"""
                Fixture.chunk(ws, id, """{"kind":"event","sequence":${base + 1},"event":{"type":"turn-item.updated","threadId":"${Fixture.THREAD}","occurredAt":"2026-01-02T00:00:00Z","payload":$streaming}}""")
                Fixture.chunk(ws, id, """{"kind":"text-delta","sequence":${base + 2},"target":"turn-item","id":"item-5","offset":99,"chunk":"?","occurredAt":"2026-01-02T00:00:02Z"}""")
                if (round == 0) withTimeout(30_000) { while (f.boundedRequests.get() == before) delay(10) }
                if (round == 0) assertEquals("One failed delta keeps text deltas on", JsonPrimitive(true), f.subscribePayload!!["acceptTextDeltas"])
            }
            withTimeout(30_000) { while (f.subscribePayload!!["acceptTextDeltas"] != JsonPrimitive(false)) delay(10) }
            assertEquals(Fixture.THREAD, f.subscribePayload!!.string("threadId"))
        }
    }

    @Test fun pageRequestCarriesTheProtocolHeaderAuthorizationAndEncodedCursor() = runBlocking<Unit> {
        Fixture(snapshotCursor = "c/1 +=&x?").use { f ->
            f.open()
            val key = f.client.state.value.threadHistory.cursorKey
            assertTrue(f.client.loadEarlierHistory().isSuccess)
            val request = f.historyRequests.single()
            assertEquals("2", request.getHeader("x-t3-orchestration-protocol"))
            assertEquals("Bearer bearer-secret", request.getHeader("Authorization"))
            assertEquals(setOf("cursor", "dedupeBodies", "compactIds"), request.requestUrl!!.queryParameterNames)
            assertEquals("c/1 +=&x?", request.requestUrl!!.queryParameter("cursor"))
            assertFalse(request.path!!.contains("c/1 +"))
            val state = f.client.state.value
            assertEquals((0..4).map { "message-$it" }, ids(state))
            assertTrue(state.threadHistory.hasMore)
            assertEquals(HistoryLoadState.Idle, state.threadHistory.load)
            assertNotEquals(key, state.threadHistory.cursorKey)
        }
    }

    @Test fun pagesUntilATurnStart() = runBlocking<Unit> {
        Fixture().use { f ->
            f.history = { cursor ->
                when (cursor) {
                    "c-1" -> Fixture.page(listOf(Fixture.row(1), Fixture.row(2, "user_message", "steer")), "c-2", true)
                    else -> Fixture.page(listOf(Fixture.row(0, "user_message")), null, false)
                }
            }
            f.open()
            assertTrue(f.client.loadEarlierHistory().isSuccess)
            assertEquals(listOf("c-1", "c-2"), f.historyRequests.map { it.requestUrl!!.queryParameter("cursor") })
            val state = f.client.state.value
            assertEquals(listOf("message-0", "message-1", "message-2", "message-3", "message-4"), ids(state))
            assertFalse(state.threadHistory.hasMore)
            assertEquals(HistoryLoadState.Idle, state.threadHistory.load)
        }
    }

    @Test fun stopsAtThePageBudgetWithoutATurnStart() = runBlocking<Unit> {
        Fixture().use { f ->
            val served = AtomicInteger()
            f.history = { val n = served.incrementAndGet(); Fixture.page(listOf(Fixture.row(100 - n)), "c-${n + 1}", true) }
            f.open()
            assertTrue(f.client.loadEarlierHistory().isSuccess)
            assertEquals(MAX_HISTORY_PAGES, f.historyRequests.size)
            assertTrue(f.client.state.value.threadHistory.hasMore)
        }
    }

    @Test fun subscribeAndReadsSendThePayloadOptIns() = runBlocking<Unit> {
        Fixture().use { f ->
            f.open()
            for (flag in listOf("acceptCompactIds", "acceptCompactTurnItems", "acceptDedupedBodies", "acceptPrunedOffWindowMessages")) {
                assertEquals(flag, JsonPrimitive(true), f.subscribePayload!![flag])
            }
            // Not requested: they need detail reads and timeline rows this client does not have.
            for (flag in listOf("acceptCompactItemBodies", "acceptDeferredWork", "acceptDeferredTurns", "acceptHistoryGap")) assertNull(f.subscribePayload!![flag])
            assertTrue(f.client.loadEarlierHistory().isSuccess)
            val history = f.historyRequests.single().requestUrl!!
            assertEquals("1", history.queryParameter("dedupeBodies"))
            assertEquals("1", history.queryParameter("compactIds"))
            assertNull(history.queryParameter("compactItemBodies"))
            f.pushEvent()
            withTimeout(5000) { while (f.boundedRequests.get() == 0) delay(20) }
            val bounded = f.boundedLog.single().requestUrl!!
            for (flag in listOf("compactTurnItems", "dedupeBodies", "compactIds", "pruneOffWindowMessages")) assertEquals(flag, "1", bounded.queryParameter(flag))
            for (flag in listOf("compactItemBodies", "deferWork", "deferTurns", "historyGap")) assertNull(bounded.queryParameter(flag))
        }
    }

    @Test fun compactSnapshotsShowTheSameRowsAsFullOnes() = runBlocking<Unit> {
        Fixture().apply { compact = true }.use { f ->
            f.open()
            assertEquals(listOf("message-3", "message-4"), ids(f.client.state.value))
            val texts = f.client.state.value.messages.map { it.text }
            f.pushEvent()
            withTimeout(5000) { while (f.boundedRequests.get() == 0) delay(20) }
            withTimeout(5000) { f.client.state.first { it.canWrite } }
            assertEquals(listOf("message-3", "message-4"), ids(f.client.state.value))
            assertEquals(texts, f.client.state.value.messages.map { it.text })
            Fixture().use { full ->
                full.open()
                assertEquals(full.client.state.value.messages, f.client.state.value.messages)
            }
        }
    }

    @Test fun unchangedBoundedWindowIsReusedOnNotModified() = runBlocking<Unit> {
        Fixture().apply { etag = "W/\"tbs-0123456789abcdef0123456789abcdef\"" }.use { f ->
            f.open()
            f.pushEvent()
            withTimeout(5000) { while (f.boundedRequests.get() == 0) delay(20) }
            withTimeout(5000) { f.client.state.first { it.canWrite } }
            assertNull(f.boundedLog[0].getHeader("If-None-Match"))
            f.pushEvent()
            withTimeout(5000) { while (f.boundedRequests.get() < 2) delay(20) }
            withTimeout(5000) { f.client.state.first { it.canWrite } }
            assertEquals(f.etag, f.boundedLog[1].getHeader("If-None-Match"))
            assertEquals(listOf("message-3", "message-4"), ids(f.client.state.value))
            assertTrue(f.client.state.value.threadHistory.hasMore)
        }
    }

    @Test fun serverWithoutEtagsIsReadWholeEveryTime() = runBlocking<Unit> {
        Fixture().use { f ->
            f.open()
            repeat(2) { round ->
                f.pushEvent()
                withTimeout(5000) { while (f.boundedRequests.get() <= round) delay(20) }
                withTimeout(5000) { f.client.state.first { it.canWrite } }
            }
            assertTrue(f.boundedLog.all { it.getHeader("If-None-Match") == null })
        }
    }

    @Test fun boundedWindowWithAnUnrestorableBodyIsReadAgainWithoutDedupe() = runBlocking<Unit> {
        Fixture().apply { etag = "W/\"tbs-0123456789abcdef0123456789abcdef\"" }.use { f ->
            f.open()
            val texts = f.client.state.value.messages.map { it.text }
            f.boundedBody = { request -> if (request.requestUrl!!.queryParameter("dedupeBodies") == "1") Fixture.blanked(f.window()) else f.window() }
            f.pushEvent()
            withTimeout(5000) { while (f.boundedRequests.get() < 2) delay(20) }
            withTimeout(5000) { f.client.state.first { it.canWrite } }
            assertEquals("1", f.boundedLog[0].requestUrl!!.queryParameter("dedupeBodies"))
            assertNull(f.boundedLog[1].requestUrl!!.queryParameter("dedupeBodies"))
            assertEquals("1", f.boundedLog[1].requestUrl!!.queryParameter("compactIds"))
            assertEquals(texts, f.client.state.value.messages.map { it.text })
            // Neither read was cached: the next refetch sends no If-None-Match.
            f.boundedBody = null
            f.pushEvent()
            withTimeout(5000) { while (f.boundedRequests.get() < 3) delay(20) }
            assertNull(f.boundedLog[2].getHeader("If-None-Match"))
        }
    }

    @Test fun historyPageWithAnUnrestorableBodyIsReadAgainWithoutDedupe() = runBlocking<Unit> {
        Fixture().use { f ->
            f.history = { _ ->
                val dedupe = f.historyRequests.last().requestUrl!!.queryParameter("dedupeBodies") == "1"
                val row = Fixture.row(1, "user_message")
                val item = row.obj("item")
                val sent = if (dedupe) JsonObject(row + ("item" to JsonObject(item + mapOf("text" to JsonPrimitive(""), "textOmitted" to JsonPrimitive(true))))) else row
                Fixture.page(listOf(sent), null, false)
            }
            f.open()
            assertTrue(f.client.loadEarlierHistory().isSuccess)
            assertEquals(listOf("1", null), f.historyRequests.map { it.requestUrl!!.queryParameter("dedupeBodies") })
            assertTrue(f.client.state.value.messages.any { it.text == "Fixture 1" })
        }
    }

    @Test fun notModifiedWindowIsNotPresentedAgain() = runBlocking<Unit> {
        Fixture().apply { etag = "W/\"tbs-0123456789abcdef0123456789abcdef\"" }.use { f ->
            f.open()
            f.pushEvent()
            withTimeout(5000) { while (f.boundedRequests.get() == 0) delay(20) }
            withTimeout(5000) { f.client.state.first { it.canWrite } }
            val shown = f.client.state.value.messages
            f.pushEvent()
            withTimeout(5000) { while (f.boundedRequests.get() < 2) delay(20) }
            withTimeout(5000) { f.client.state.first { it.canWrite } }
            assertEquals(f.etag, f.boundedLog[1].getHeader("If-None-Match"))
            assertSame(shown, f.client.state.value.messages)
        }
    }

    @Test fun forgettingTheEnvironmentDropsItsCachedWindows() = runBlocking<Unit> {
        Fixture().apply { etag = "W/\"tbs-0123456789abcdef0123456789abcdef\"" }.use { f ->
            f.open()
            f.pushEvent()
            withTimeout(5000) { while (f.boundedRequests.get() == 0) delay(20) }
            withTimeout(5000) { f.client.state.first { it.canWrite } }
            val cache = T3Client::class.java.getDeclaredField("boundedEtags").apply { isAccessible = true }.get(f.client) as BoundedEtagCache<*>
            assertEquals(1, cache.size)
            f.client.forgetEnvironment("env")
            assertEquals(0, cache.size)
        }
    }

    @Test fun earlierUserMessageKeepsPagingPastATurnStart() = runBlocking<Unit> {
        Fixture().use { f ->
            f.history = { cursor ->
                when (cursor) {
                    // A steer starts no turn, and the server says a user prompt comes earlier.
                    "c-1" -> Fixture.json(buildJsonObject {
                        put("snapshotSequence", 42); put("items", JsonArray(listOf(Fixture.row(2, "user_message", "steer")))); put("nextCursor", "c-2")
                        put("hasMoreHistory", true); put("hasEarlierUserMessage", true)
                    }.toString())
                    else -> Fixture.page(listOf(Fixture.row(1, "user_message")), "c-3", true)
                }
            }
            f.open()
            assertTrue(f.client.loadEarlierHistory().isSuccess)
            // The second page holds a user prompt and no `hasEarlierUserMessage`: paging stops there.
            assertEquals(listOf("c-1", "c-2"), f.historyRequests.map { it.requestUrl!!.queryParameter("cursor") })
            assertTrue(f.client.state.value.threadHistory.hasMore)
        }
    }

    @Test fun historyThatDoesNotAdvanceFails() = runBlocking<Unit> {
        Fixture().use { f ->
            f.history = { cursor -> Fixture.page(listOf(Fixture.row(1)), cursor, true) }
            f.open()
            assertEquals(HISTORY_NOT_ADVANCED, f.client.loadEarlierHistory().exceptionOrNull()?.message)
            val history = f.client.state.value.threadHistory
            assertEquals(HistoryLoadState.Error, history.load)
            assertEquals(HISTORY_NOT_ADVANCED, history.message)
            assertEquals(listOf("message-3", "message-4"), ids(f.client.state.value))
        }
    }

    @Test fun pageForAReplacedCursorIsDropped() = runBlocking<Unit> {
        Fixture().use { f ->
            f.gate = CountDownLatch(1)
            f.open()
            val load = async { f.client.loadEarlierHistory() }
            assertTrue(withContext(Dispatchers.IO) { f.historyArrived.await(30, TimeUnit.SECONDS) })
            // The window slid past everything held: a new top replaces the one the page was read for.
            val loadingKey = f.client.state.value.threadHistory.cursorKey
            f.pushSnapshot(Fixture.slid("c-new", listOf(10, 11)))
            withTimeout(30_000) { f.client.state.first { it.threadHistory.load == HistoryLoadState.Idle && it.threadHistory.cursorKey != loadingKey } }
            val key = f.client.state.value.threadHistory.cursorKey
            f.gate!!.countDown()
            assertTrue(load.await().isSuccess)
            val state = f.client.state.value
            assertEquals(listOf("message-10", "message-11"), ids(state))
            assertEquals(key, state.threadHistory.cursorKey)
            // The next load reads the new cursor.
            f.gate = null
            assertTrue(f.client.loadEarlierHistory().isSuccess)
            assertEquals("c-new", f.historyRequests.last().requestUrl!!.queryParameter("cursor"))
        }
    }

    @Test fun disconnectDuringAFetchAppliesNothingAndNeverRetries() = runBlocking<Unit> {
        Fixture().use { f ->
            f.gate = CountDownLatch(1)
            f.open()
            val load = async { f.client.loadEarlierHistory() }
            assertTrue(withContext(Dispatchers.IO) { f.historyArrived.await(30, TimeUnit.SECONDS) })
            f.client.disconnect()
            f.gate!!.countDown()
            assertEquals(HISTORY_RECONNECT, load.await().exceptionOrNull()?.message)
            assertEquals(1, f.historyRequests.size)
            assertNotEquals(HistoryLoadState.Loading, f.client.state.value.threadHistory.load)
            assertFalse(f.client.state.value.messages.any { it.id == "message-0" })
            // Disconnected, a load fails at once without a request.
            assertEquals(HISTORY_RECONNECT, f.client.loadEarlierHistory().exceptionOrNull()?.message)
            assertEquals(1, f.historyRequests.size)
        }
    }

    @Test fun invalidCursorShowsAnErrorAndRefetchesTheWindow() = runBlocking<Unit> {
        Fixture().use { f ->
            f.history = { Fixture.error(400, """{"_tag":"OrchestrationHistoryError","code":"bad_request","reason":"invalid_history_cursor","traceId":"t"}""") }
            f.open()
            val before = f.boundedRequests.get()
            assertEquals(HISTORY_FAILED, f.client.loadEarlierHistory().exceptionOrNull()?.message)
            assertEquals(HISTORY_FAILED, f.client.state.value.threadHistory.message)
            withTimeout(30_000) { while (f.boundedRequests.get() == before) delay(20) }
        }
    }

    @Test fun typedNotFoundSaysTheThreadIsGone() = runBlocking<Unit> {
        Fixture().use { f ->
            f.history = { Fixture.error(404, """{"_tag":"OrchestrationHistoryError","code":"not_found","reason":"thread_not_found","traceId":"t"}""") }
            f.open()
            assertEquals(HISTORY_THREAD_GONE, f.client.loadEarlierHistory().exceptionOrNull()?.message)
            assertTrue(f.client.state.value.threadHistory.supported)
        }
    }

    @Test fun serverErrorShowsAGenericMessageWithoutTheCursor() = runBlocking<Unit> {
        Fixture(snapshotCursor = "secret-cursor").use { f ->
            f.history = { Fixture.error(500, """{"_tag":"OrchestrationHistoryError","code":"internal","reason":"secret-cursor exploded","traceId":"t"}""") }
            f.open()
            val failure = f.client.loadEarlierHistory().exceptionOrNull()!!
            assertEquals(HISTORY_FAILED, failure.message)
            val state = f.client.state.value
            assertEquals(HistoryLoadState.Error, state.threadHistory.load)
            assertFalse(state.toString().contains("secret-cursor"))
            assertFalse(state.error.orEmpty().contains("secret-cursor"))
            assertEquals(ConnectionStatus.Connected, state.connection)
        }
    }

    @Test fun missingHistoryRouteHidesOlderHistory() = runBlocking<Unit> {
        Fixture().use { f ->
            f.history = { MockResponse().setResponseCode(404) }
            f.open()
            // One untyped 404 may be a proxy while the server restarts: still retryable.
            assertEquals(HISTORY_FAILED, f.client.loadEarlierHistory().exceptionOrNull()?.message)
            assertTrue(f.client.state.value.threadHistory.supported)
            assertTrue(f.client.loadEarlierHistory().isFailure)
            assertFalse(f.client.state.value.threadHistory.supported)
            assertTrue(f.client.loadEarlierHistory().isSuccess)
            assertEquals(2, f.historyRequests.size)
        }
    }

    @Test fun missingBoundedRouteFallsBackToTheProjectionRpc() = runBlocking<Unit> {
        Fixture().use { f ->
            f.boundedRoute = false
            f.open()
            f.pushEvent()
            withTimeout(30_000) { while (f.projectionRpcs.get() == 0) delay(20) }
            assertTrue(f.client.state.value.threadHistory.supported)
            f.pushEvent()
            val state = withTimeout(30_000) { f.client.state.first { !it.threadHistory.supported } }
            withTimeout(30_000) { while (f.projectionRpcs.get() < 2) delay(20) }
            assertEquals(2, f.boundedRequests.get())
            assertEquals(listOf("message-3", "message-4"), ids(state))
            assertTrue(f.client.loadEarlierHistory().isSuccess)
            assertTrue(f.historyRequests.isEmpty())
        }
    }

    @Test fun boundedRefetchKeepsLoadedRowsThatStillConnect() = runBlocking<Unit> {
        Fixture().use { f ->
            f.open()
            assertTrue(f.client.loadEarlierHistory().isSuccess)
            val key = f.client.state.value.threadHistory.cursorKey
            f.pushEvent()
            withTimeout(30_000) { while (f.boundedRequests.get() == 0) delay(20) }
            withTimeout(30_000) { f.client.state.first { it.canWrite } }
            val state = f.client.state.value
            assertEquals((0..4).map { "message-$it" }, ids(state))
            assertEquals(key, state.threadHistory.cursorKey)
        }
    }

    @Test fun eventBurstRefetchesAtMostOncePerIntervalAndAlwaysFetchesTheEnd() = runBlocking<Unit> {
        Fixture(refreshMillis = 2_000).use { f ->
            f.open()
            f.pushEvent()
            withTimeout(30_000) { while (f.boundedRequests.get() == 0) delay(20) }
            withTimeout(30_000) { f.client.state.first { it.canWrite } }
            // A burst right after a refetch waits out the interval, then fetches once for all of it.
            repeat(5) { f.pushEvent() }
            withTimeout(30_000) { f.client.state.first { !it.canWrite } }
            delay(300)
            assertEquals(1, f.boundedRequests.get())
            assertFalse(f.client.state.value.canWrite)
            withTimeout(30_000) { f.client.state.first { it.canWrite } }
            delay(2_200)
            assertEquals(2, f.boundedRequests.get())
            assertTrue(f.client.state.value.canWrite)
        }
    }

    @Test fun refetchWithANewCursorForTheSameTopKeepsTheLoad() = runBlocking<Unit> {
        Fixture().use { f ->
            f.gate = CountDownLatch(1)
            f.open()
            val load = async { f.client.loadEarlierHistory() }
            assertTrue(withContext(Dispatchers.IO) { f.historyArrived.await(30, TimeUnit.SECONDS) })
            val key = f.client.state.value.threadHistory.cursorKey
            // The server encodes its snapshot sequence into the cursor: same window top, new cursor string.
            f.pushSnapshot(Fixture.bounded("c-1-seq-12"))
            f.pushEvent()
            withTimeout(30_000) { while (f.boundedRequests.get() == 0) delay(20) }
            withTimeout(30_000) { f.client.state.first { it.canWrite } }
            assertEquals(key, f.client.state.value.threadHistory.cursorKey)
            assertEquals(HistoryLoadState.Loading, f.client.state.value.threadHistory.load)
            f.gate!!.countDown()
            assertTrue(load.await().isSuccess)
            val state = f.client.state.value
            assertEquals((0..4).map { "message-$it" }, ids(state))
            assertNotEquals(key, state.threadHistory.cursorKey)
            assertEquals(listOf("c-1"), f.historyRequests.map { it.requestUrl!!.queryParameter("cursor") })
        }
    }

    @Test fun anOversizedFallbackRetriesTheBoundedRoute() = runBlocking<Unit> {
        Fixture().use { f ->
            f.boundedRoute = false
            f.open()
            f.pushEvent()
            withTimeout(30_000) { while (f.projectionRpcs.get() < 1) delay(20) }
            f.pushEvent()
            withTimeout(30_000) { f.client.state.first { !it.threadHistory.supported } }
            withTimeout(30_000) { while (f.projectionRpcs.get() < 2) delay(20) }
            // Stuck on the RPC, the long thread no longer fits: it closes and the routes count as present again.
            f.bigRpc = true
            f.pushEvent()
            withTimeout(30_000) { f.client.state.first { it.error == THREAD_TOO_LARGE } }
            assertTrue(f.client.state.value.threadHistory.supported)
            f.bigRpc = false; f.boundedRoute = true
            val before = f.boundedRequests.get()
            f.client.selectThread(Fixture.THREAD)
            withTimeout(30_000) { f.client.state.first { it.selectedThreadId == Fixture.THREAD && it.canWrite } }
            f.pushEvent()
            withTimeout(30_000) { while (f.boundedRequests.get() == before) delay(20) }
            assertTrue(f.client.state.value.threadHistory.supported)
        }
    }
}
