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

/** Thread handoff: wire parsing, the capability gate, the closed composer, and `threadHandoff.*` calls sent once. */
class ThreadHandoffTest {
    private fun json(value: String) = Json.parseToJsonElement(value).jsonObject

    @Test fun parsesEveryHandoffStateAndIgnoresUnknownOnes() {
        assertNull(threadHandoff(null))
        assertNull(threadHandoff(JsonPrimitive("departed")))
        assertNull(threadHandoff(json("""{"state":"teleporting","handoffId":"h","environmentId":"b","label":"B"}""")))
        assertNull("A move needs its target", threadHandoff(json("""{"state":"pending","handoffId":"h","label":"B"}""")))
        assertEquals(ThreadHandoff(HandoffState.Pending, "h", "b", "B", projectId = "p"),
            threadHandoff(json("""{"state":"pending","handoffId":"h","environmentId":"b","label":"B","projectId":"p","continuationPrompt":"go","acceptedAt":"2026-12-01T00:00:00Z"}""")))
        assertEquals(HandoffState.Departing, threadHandoff(json("""{"state":"departing","handoffId":"h","environmentId":"b","label":"B","confirmingImport":true}"""))?.state)
        assertEquals(ThreadHandoff(HandoffState.Departed, "h", "b", "B", threadId = "t2"),
            threadHandoff(json("""{"state":"departed","handoffId":"h","environmentId":"b","label":"B","threadId":"t2"}""")))
        assertEquals(ThreadHandoff(HandoffState.Failed, "h", "b", "B", lastError = "Disk full"),
            threadHandoff(json("""{"state":"failed","handoffId":"h","environmentId":"b","label":"B","lastError":"Disk full"}""")))
    }

    @Test fun acceptedRequestCarriesItsFailure() {
        val projection = json("""{"thread":{"id":"t"},"visibleTurnItems":[
            {"position":1,"visibility":"local","item":{"id":"i1","type":"handoff_request","handoffStatus":"accepted","acceptedHandoffId":"h1","failure":"Target offline"}}]}""")
        val request = toolActivities(projection).single().handoffRequest!!
        assertEquals(HandoffRequestStatus.Accepted, request.status)
        assertEquals("h1", request.acceptedHandoffId)
        assertEquals("Target offline", request.failure)
    }

    @Test fun shellRowsCarryTheirHandoffAndOldRowsHaveNone() {
        assertNull(threadSummary(json("""{"id":"t","projectId":"p","title":"T"}""")).handoff)
        val moved = threadSummary(json("""{"id":"t","projectId":"p","title":"T","movedFrom":{"environmentId":"a","threadId":"t0"}}"""))
        assertEquals(ThreadTarget("a", "t0"), moved.movedFrom)
        assertEquals("An omitted key keeps it", moved.movedFrom, applyThreadSummaryPatch(moved, json("""{"title":"U"}""")).movedFrom)
        assertNull(applyThreadSummaryPatch(moved, json("""{"movedFrom":null}""")).movedFrom)
        assertNull("Malformed", threadSummary(json("""{"id":"t","projectId":"p","title":"T","movedFrom":{"environmentId":"a"}}""")).movedFrom)
        val row = threadSummary(json("""{"id":"t","projectId":"p","title":"T","handoff":{"state":"departed","handoffId":"h","environmentId":"b","label":"B","threadId":"t2"}}"""))
        assertEquals("t2", row.handoff?.threadId)
    }

    @Test fun shellRowsAndPatchesCarryTheCaptainRole() {
        fun row(captain: String) = threadSummary(json("""{"id":"t","projectId":"p","title":"T"$captain}"""))
        assertNull(row("").captain)
        assertNull(row(""","captain":null""").captain)
        assertNull("Malformed", row(""","captain":{"status":"Planning"}""").captain)
        assertEquals(ThreadCaptain("2026-01-01T10:00:00Z"), row(""","captain":{"promotedAt":"2026-01-01T10:00:00Z","status":null,"later":1}""").captain)
        val captain = row(""","captain":{"promotedAt":"2026-01-01T10:00:00Z","status":"Planning"}""")
        assertEquals(ThreadCaptain("2026-01-01T10:00:00Z", "Planning"), captain.captain)
        assertEquals("An omitted key keeps it", captain.captain, applyThreadSummaryPatch(captain, json("""{"title":"U"}""")).captain)
        assertEquals("Reviewing", applyThreadSummaryPatch(captain, json("""{"captain":{"promotedAt":"2026-01-01T10:00:00Z","status":"Reviewing"}}""")).captain?.status)
        assertNull("An explicit null ends the role", applyThreadSummaryPatch(captain, json("""{"captain":null}""")).captain)
        assertEquals(captain.captain, applyThreadSummaryPatch(row(""), json("""{"captain":{"promotedAt":"2026-01-01T10:00:00Z","status":"Planning"}}""")).captain)
    }

    @Test fun handoffRequestItemsBecomeTheirOwnActivity() {
        val projection = json("""{"thread":{"id":"t"},"visibleTurnItems":[
            {"position":1,"visibility":"local","item":{"id":"i1","threadId":"t","type":"handoff_request","environmentId":"b","label":"B","projectId":"p","handoffStatus":"pending"}},
            {"position":2,"visibility":"inherited","sourceThreadId":"parent","sourceItemId":"i0","item":{"id":"i2","type":"handoff_request","handoffStatus":"pending"}},
            {"position":3,"visibility":"local","item":{"id":"i3","type":"handoff_request","handoffStatus":"accepted","acceptedEnvironmentId":"b","acceptedLabel":"B"}},
            {"position":4,"visibility":"local","item":{"id":"i4","type":"handoff_request","handoffStatus":"exploded"}}]}""")
        val activities = toolActivities(projection)
        assertEquals(listOf("handoff_request"), activities.map { it.kind }.distinct())
        assertEquals(HandoffRequest("i1", "t", HandoffRequestStatus.Pending, environmentId = "b", label = "B", projectId = "p"), activities[0].handoffRequest)
        assertTrue(activities[1].handoffRequest!!.inherited)
        assertEquals("parent", activities[1].handoffRequest!!.threadId)
        assertEquals(HandoffRequestStatus.Accepted, activities[2].handoffRequest!!.status)
        assertEquals("B", activities[2].handoffRequest!!.acceptedLabel)
        assertNull("An unknown status stays a plain row", activities[3].handoffRequest)
        // Legacy projections have no visibility: the item is the thread's own.
        val legacy = toolActivities(json("""{"thread":{"id":"t"},"turnItems":[{"id":"i","type":"handoff_request","handoffStatus":"pending"}]}""")).single()
        assertFalse(legacy.handoffRequest!!.inherited)
    }

    @Test fun messagesKeepTheirLinkedSender() {
        val projection = json("""{"thread":{"id":"t"},"messages":[
            {"id":"thread:import:0a1b:continue","role":"user","text":"Continue","linkedSender":{"threadId":"old","environmentId":"a"}},
            {"id":"m2","role":"user","text":"Hi"}],"turnItems":[]}""")
        val messages = conversationMessages(projection)
        assertTrue(messages[0].linkedSender)
        assertEquals("a", messages[0].linkedSenderEnvironmentId)
        assertTrue(isThreadMoveMessage(messages[0].id, messages[0].linkedSender))
        assertFalse(messages[1].linkedSender)
    }

    @Test fun supportNeedsLinksThreadImportAndLinkingOn() {
        fun config(peerLinks: String?, threadImport: String?, enabled: String?) = json(buildString {
            append("""{"environment":{"capabilities":{""")
            append(listOfNotNull(peerLinks?.let { "\"peerLinks\":$it" }, threadImport?.let { "\"threadImport\":$it" }).joinToString(","))
            append("""}},"settings":{""")
            enabled?.let { append("\"linkedEnvironmentsEnabled\":$it") }
            append("}}")
        })
        assertTrue(threadHandoffSupported(config("true", "true", "true")))
        assertFalse("Older servers advertise neither", threadHandoffSupported(config(null, null, null)))
        assertFalse(threadHandoffSupported(config("true", null, "true")))
        assertFalse(threadHandoffSupported(config("true", "true", "false")))
        assertFalse(threadHandoffSupported(config("true", "true", null)))
        assertFalse(threadHandoffSupported(config("\"true\"", "true", "true")))
    }

    @Test fun optionsParseAndSkipMalformedRows() {
        val options = threadHandoffOptions(json("""{"options":[
            {"environmentId":"a","label":"A","projectId":"p","reason":null},
            {"environmentId":"b","label":"B","projectId":null,"reason":"No project","projectSelectionRequired":true,"projectChoices":[{"id":"p1","title":"Trefoil","workspaceRoot":"/src"},{"title":"no id"}]},
            {"label":"no id"},
            {"environmentId":"c","label":"C","projectId":null,"reason":"Offline"}]}"""))
        assertEquals(listOf("a", "b", "c"), options.map { it.environmentId })
        assertTrue(options[0].movable)
        assertEquals(listOf(HandoffProjectChoice("p1", "Trefoil", "/src")), options[1].projectChoices)
        assertTrue(options[1].movable)
        assertFalse(options[2].movable)
        assertEquals(emptyList<ThreadHandoffOption>(), threadHandoffOptions(json("{}")))
    }

    @Test fun payloadsSendOptionalFieldsOnlyWhenSet() {
        assertEquals(setOf("threadId", "environmentId"), threadHandoffStartPayload("t", "b", null, null).keys)
        assertEquals(json("""{"threadId":"t","environmentId":"b","projectId":"p","turnItemId":"i"}"""), threadHandoffStartPayload("t", "b", "p", "i"))
        assertEquals(json("""{"threadId":"t"}"""), threadHandoffCancelPayload("t", null))
        assertEquals(json("""{"threadId":"t","turnItemId":"i"}"""), threadHandoffCancelPayload("t", "i"))
        assertEquals(json("""{"threadId":"t","handoffId":"h"}"""), threadHandoffCancelPayload("t", null, "h"))
    }

    private class Fixture(capabilities: String = """"peerLinks":true,"threadImport":true""", linking: Boolean = true, startTimeoutMillis: Long = 600_000) : AutoCloseable {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = T3Client(scope, handoffStartTimeoutMillis = startTimeoutMillis)
        val server = MockWebServer()
        val calls = CopyOnWriteArrayList<Pair<String, JsonObject>>()
        @Volatile var handoff: String? = null
        @Volatile var reply: (String) -> String? = { tag -> if (tag == "threadHandoff.options") OPTIONS else "{}" }
        init {
            val config = """{"providers":[],"environment":{"capabilities":{$capabilities}},"settings":{"linkedEnvironmentsEnabled":$linking}}"""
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
                            val tag = frame.string("tag")
                            when {
                                tag == "server.getConfig" -> complete(webSocket, id, config)
                                tag == "subscribeServerConfig" -> chunk(webSocket, id, """{"version":1,"type":"snapshot","config":$config}""")
                                tag == "orchestration.subscribeShell" -> chunk(webSocket, id, """{"kind":"snapshot","snapshot":{"snapshotSequence":10,"projects":[{"id":"p","title":"P","workspaceRoot":"/w"}],"threads":[{"id":"t","projectId":"p","title":"T"}]}},{"kind":"synchronized"}""")
                                tag == "orchestration.subscribeThread" -> chunk(webSocket, id, """{"kind":"snapshot","projection":${projection()}},{"kind":"synchronized"}""")
                                tag == "orchestration.getThreadProjection" -> complete(webSocket, id, projection())
                                tag == "orchestration.dispatchCommand" -> { calls += tag to frame.obj("payload"); complete(webSocket, id, """{"sequence":11}""") }
                                tag.startsWith("threadHandoff.") -> {
                                    calls += tag to frame.obj("payload")
                                    val answer = reply(tag)
                                    if (answer == SILENT) return
                                    answer?.let { complete(webSocket, id, it) }
                                        ?: webSocket.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Failure","cause":[{"_tag":"Fail","error":{"_tag":"ThreadHandoffError","message":"No"}}]}}""")
                                }
                            }
                        }
                    })
                    else -> MockResponse().setResponseCode(404)
                }
            }
            server.start()
        }
        fun projection(): String {
            val field = handoff?.let { ""","handoff":$it""" }.orEmpty()
            return """{"thread":{"id":"t","projectId":"p"$field},"messages":[{"id":"m","role":"user","text":"Hello"}],"runs":[],"turnItems":[],"runtimeRequests":[]}"""
        }
        suspend fun connect() {
            client.connect(SavedEnvironment("env", "Fixture", server.url("/").toString(), "bearer-secret"))
            withTimeout(30_000) { client.state.first { it.canWriteThreads } }
        }
        suspend fun select(): ClientState {
            client.selectThread("t")
            return withTimeout(30_000) { client.state.first { it.selectedThreadId == "t" && it.canWrite && it.messages.isNotEmpty() } }
        }
        fun calls(tag: String) = calls.filter { it.first == tag }.map { it.second }
        override fun close() { client.close(); scope.cancel(); server.shutdown() }
        companion object {
            /** [reply] value: the server never answers (a long depart). */
            const val SILENT = "silent"
            const val OPTIONS = """{"options":[{"environmentId":"b","label":"B","projectId":"p","reason":null}]}"""
            fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
            fun complete(ws: WebSocket, id: String, value: String) { ws.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Success","value":$value}}""") }
            fun chunk(ws: WebSocket, id: String, value: String) { ws.send("""{"_tag":"Chunk","requestId":"$id","values":[$value]}""") }
        }
    }

    @Test fun capabilityIsPublishedOnConnect() = runBlocking<Unit> {
        Fixture().use { f -> f.connect(); assertTrue(f.client.state.value.threadHandoffSupported) }
        Fixture(capabilities = """"peerLinks":true""").use { f -> f.connect(); assertFalse(f.client.state.value.threadHandoffSupported) }
        Fixture(linking = false).use { f -> f.connect(); assertFalse(f.client.state.value.threadHandoffSupported) }
    }

    @Test fun aThreadWithoutHandoffSendsAsBefore() = runBlocking<Unit> {
        Fixture(capabilities = "").use { f ->
            f.connect()
            val state = f.select()
            assertNull(state.selectedHandoff)
            f.client.sendMessage("Hi")
            assertEquals(1, f.calls("orchestration.dispatchCommand").size)
        }
    }

    @Test fun aMovedThreadRefusesMessagesWithoutSendingThem() = runBlocking<Unit> {
        for (moving in listOf("""{"state":"departing","handoffId":"h","environmentId":"b","label":"B"}""", """{"state":"departed","handoffId":"h","environmentId":"b","label":"B","threadId":"t2"}""")) {
            Fixture().use { f ->
                f.handoff = moving
                f.connect()
                val state = f.select()
                assertTrue(state.selectedHandoff.closesComposer)
                val error = runCatching { f.client.sendMessage("Hi") }.exceptionOrNull()
                assertTrue(error?.message.orEmpty().contains("moved"))
                val queued = runCatching { f.client.sendMessage("Hi", FollowUpMode.Queue) }.exceptionOrNull()
                assertTrue(queued?.message.orEmpty().contains("moved"))
                assertTrue(f.calls("orchestration.dispatchCommand").isEmpty())
                assertEquals(ConnectionStatus.Connected, f.client.state.value.connection)
            }
        }
    }

    @Test fun aPendingMoveStillSends() = runBlocking<Unit> {
        Fixture().use { f ->
            f.handoff = """{"state":"pending","handoffId":"h","environmentId":"b","label":"B"}"""
            f.connect()
            assertEquals(HandoffState.Pending, f.select().selectedHandoff?.state)
            f.client.sendMessage("Keep it here")
            assertEquals(1, f.calls("orchestration.dispatchCommand").size)
        }
    }

    @Test fun optionsAreReadOnlyFromServersThatMoveThreads() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            assertEquals(listOf(ThreadHandoffOption("b", "B", projectId = "p")), f.client.handoffOptions("t"))
            assertEquals(listOf(json("""{"threadId":"t"}""")), f.calls("threadHandoff.options"))
            assertTrue(f.calls("orchestration.dispatchCommand").isEmpty())
        }
        Fixture(capabilities = "").use { f ->
            f.connect()
            assertTrue(runCatching { f.client.handoffOptions("t") }.isFailure)
            assertTrue(f.calls.isEmpty())
        }
    }

    @Test fun startAndCancelAreEachSentOnce() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            f.client.startHandoff("t", "b", "p", "i")
            f.client.cancelHandoff("t", null)
            f.client.cancelHandoff("t", "i")
            f.client.cancelHandoff("t", null, "h")
            assertEquals(listOf(json("""{"threadId":"t","environmentId":"b","projectId":"p","turnItemId":"i"}""")), f.calls("threadHandoff.start"))
            assertEquals(listOf(json("""{"threadId":"t"}"""), json("""{"threadId":"t","turnItemId":"i"}"""), json("""{"threadId":"t","handoffId":"h"}""")), f.calls("threadHandoff.cancel"))
        }
    }

    @Test fun aRejectedMoveKeepsTheSessionAndIsNotRetried() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            f.reply = { null }
            val error = runCatching { f.client.startHandoff("t", "b", null, null) }.exceptionOrNull()
            assertTrue(error is ThreadHandoffRefused)
            assertEquals("The server's own reason is shown", "No", error?.message)
            assertEquals("No", runCatching { f.client.handoffOptions("t") }.exceptionOrNull()?.message)
            assertEquals(1, f.calls("threadHandoff.start").size)
            assertEquals(ConnectionStatus.Connected, f.client.state.value.connection)
            assertTrue(f.client.state.value.canWriteThreads)
        }
    }

    @Test fun aSlowStartCountsAsStartedOnceTheThreadDeparts() = runBlocking<Unit> {
        Fixture(startTimeoutMillis = 300).use { f ->
            f.handoff = """{"state":"departing","handoffId":"h","environmentId":"b","label":"B"}"""
            f.connect()
            f.select()
            f.reply = { if (it == "threadHandoff.start") Fixture.SILENT else "{}" }
            f.client.startHandoff("t", "b", null, null)
            assertEquals(1, f.calls("threadHandoff.start").size)
            assertEquals(ConnectionStatus.Connected, f.client.state.value.connection)
        }
        Fixture(startTimeoutMillis = 300).use { f ->
            f.connect()
            f.select()
            f.reply = { if (it == "threadHandoff.start") Fixture.SILENT else "{}" }
            assertTrue(runCatching { f.client.startHandoff("t", "b", null, null) }.exceptionOrNull() is UncertainOutcomeException)
            assertEquals(1, f.calls("threadHandoff.start").size)
        }
    }

    @Test fun oldServersNeverReceiveHandoffCalls() = runBlocking<Unit> {
        Fixture(capabilities = "").use { f ->
            f.connect()
            assertTrue(runCatching { f.client.startHandoff("t", "b", null, null) }.isFailure)
            assertTrue(runCatching { f.client.cancelHandoff("t", "i") }.isFailure)
            assertTrue(f.calls.isEmpty())
        }
    }
}
