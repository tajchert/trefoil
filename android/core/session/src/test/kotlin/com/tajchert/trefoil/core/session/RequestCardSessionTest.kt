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

/** `secret_request` and `feedback_request` items through every path into the thread, and their answers sent once. */
class RequestCardSessionTest {
    private fun json(value: String) = Json.parseToJsonElement(value).jsonObject

    private val secretItem = """{"id":"s1","threadId":"t","runId":"r","nodeId":null,"ordinal":2,"type":"secret_request","status":"running","label":"Example login",
        "reason":" To deploy ","url":"https://example.com/keys","delivery":"file","secretStatus":"pending","answerSecretName":null,"fields":[
        {"name":"user","label":"Email","placeholder":"you@example.com","secret":false},{"name":"password","label":"Password","secret":true},{"name":"otp","label":"Code","optional":true}]}"""
    private val secret = SecretRequest("s1", "t", SecretRequestStatus.Pending, "Example login", "To deploy", "https://example.com/keys", toFile = true, fields = listOf(
        SecretRequestField("user", "Email", "you@example.com", secret = false), SecretRequestField("password", "Password"), SecretRequestField("otp", "Code", optional = true)))
    private val feedbackItem = """{"id":"f1","threadId":"t","runId":"r","nodeId":null,"ordinal":3,"type":"feedback_request","status":"running","feedbackStatus":"pending",
        "preview":{"kind":"bug","subject":"Tool","expected":"Works","actual":"Fails","workaround":"","trace":{"turns":1,"truncated":false,"entries":[{"turn":1,"type":"user","length":5}]}},
        "conversationTrace":{"turns":1,"truncated":false,"entries":[{"turn":1,"type":"user","length":5,"text":"Hello"}]}}"""
    private val feedback = FeedbackRequest("f1", "t", FeedbackRequestStatus.Pending,
        FeedbackPreview("bug", "Tool", "Works", "Fails", "", FeedbackTrace(1, false, listOf(FeedbackTraceEntry(1, "user", length = 5)))),
        FeedbackTrace(1, false, listOf(FeedbackTraceEntry(1, "user", length = 5, text = "Hello"))))

    private fun row(position: Int, item: String, extra: String = "") =
        """{"position":$position,"visibility":"local","sourceThreadId":"t","sourceItemId":"${json(item).string("id")}","item":$item$extra}"""
    private fun projection(vararg items: String) = json("""{"thread":{"id":"t","title":"T"},"updatedAt":"2026-01-01T00:00:00Z","runs":[],"attempts":[],"messages":[],"plans":[],"subagents":[],
        "turnItems":[${items.joinToString(",")}],"visibleTurnItems":[${items.withIndex().joinToString(",") { (index, item) -> row(index, item) }}]}""")
    private fun assertBoth(projection: JsonObject) {
        val activities = toolActivities(projection)
        assertEquals(secret, activities.single { it.kind == "secret_request" }.secretRequest)
        assertEquals(feedback, activities.single { it.kind == "feedback_request" }.feedbackRequest)
    }

    // Parsing

    @Test fun itemsBecomeRequests() = assertBoth(projection(secretItem, feedbackItem))

    @Test fun everyStatusParsesAndUnknownOnesStayPlainRows() {
        fun one(item: String) = toolActivities(projection(item)).single()
        for ((wire, status) in mapOf("saved" to SecretRequestStatus.Saved, "declined" to SecretRequestStatus.Declined, "cancelled" to SecretRequestStatus.Cancelled))
            assertEquals(status, one(secretItem.replace("\"secretStatus\":\"pending\"", "\"secretStatus\":\"$wire\"")).secretRequest?.status)
        for ((wire, status) in mapOf("sent" to FeedbackRequestStatus.Sent, "declined" to FeedbackRequestStatus.Declined, "cancelled" to FeedbackRequestStatus.Cancelled))
            assertEquals(status, one(feedbackItem.replace("\"feedbackStatus\":\"pending\"", "\"feedbackStatus\":\"$wire\"")).feedbackRequest?.status)
        assertNull(one(secretItem.replace("\"secretStatus\":\"pending\"", "\"secretStatus\":\"exploded\"")).secretRequest)
        assertNull(one(feedbackItem.replace("\"feedbackStatus\":\"pending\"", "\"feedbackStatus\":\"exploded\"")).feedbackRequest)
        assertNull("A field it cannot read", one(secretItem.replace("\"name\":\"otp\"", "\"name\":7")).secretRequest)
        assertNull(one(secretItem.replace("\"type\":\"secret_request\"", "\"type\":\"command_execution\"")).secretRequest)
    }

    @Test fun olderItemsWithoutTheNewFieldsAskForOneHiddenValue() {
        val old = toolActivities(projection("""{"id":"s","type":"secret_request","label":"Key","reason":"","secretStatus":"pending"}""")).single().secretRequest!!
        assertNull(old.fields); assertNull(old.url); assertFalse(old.toFile)
        assertEquals("t", old.threadId)
    }

    @Test fun anUnknownDeliveryPromisesNothingAndStaysAPlainRow() {
        fun one(delivery: String) = toolActivities(projection(secretItem.replace("\"delivery\":\"file\"", "\"delivery\":$delivery"))).single()
        for (unknown in listOf("\"environment\"", "\"\"", "7", "{}")) assertNull(unknown, one(unknown).secretRequest)
        assertFalse(one("null").secretRequest!!.toFile)
        assertTrue(one("\"file\"").secretRequest!!.toFile)
    }

    @Test fun aForkedCopyBelongsToTheThreadThatAsked() {
        val projection = json("""{"thread":{"id":"fork"},"visibleTurnItems":[
            {"position":0,"visibility":"inherited","sourceThreadId":"t","sourceItemId":"s1","item":$secretItem},{"position":1,"visibility":"inherited","sourceThreadId":"t","sourceItemId":"f1","item":$feedbackItem}]}""")
        val (first, second) = toolActivities(projection)
        assertEquals("t" to "s1", first.secretRequest!!.let { it.threadId to it.itemId })
        assertTrue(first.secretRequest!!.inherited && second.feedbackRequest!!.inherited)
    }

    @Test fun aReportWithPartsItCannotShowIsMarkedIncomplete() {
        fun report(from: String, to: String): FeedbackRequest {
            assertTrue(from in feedbackItem)
            return feedbackRequest(json(feedbackItem.replace(from, to)), "t", "local")!!
        }
        assertFalse("New report field", report("\"kind\":\"bug\"", "\"kind\":\"bug\",\"screenshot\":\"data\"").complete)
        assertFalse("New entry type", report("\"length\":5}", "\"length\":5},{\"turn\":1,\"type\":\"file\"}").complete)
        assertFalse("Missing text", report("\"subject\":\"Tool\",", "").complete)
        assertTrue("An empty new field sends nothing", report("\"kind\":\"bug\"", "\"kind\":\"bug\",\"screenshot\":null").complete)
        val conversation = report("\"text\":\"Hello\"", "\"text\":\"Hello\",\"files\":[1]")
        assertTrue(conversation.complete)
        assertNull("A conversation it cannot show is not offered", conversation.conversationTrace)
    }

    // Paths into the thread

    @Test fun requestsSurviveAnOlderHistoryPage() {
        val item = """{"id":"m","type":"assistant_message","threadId":"t","runId":null,"nodeId":null,"status":"completed","ordinal":9,"text":"Later"}"""
        val rows = listOf(json(row(0, secretItem)), json(row(1, feedbackItem)))
        assertBoth(ThreadHistoryMerge.mergeOlderPage(projection(item), HistoryPage(rows, null, false, emptyList(), 1)))
        // And a pending request already in the window survives a page landing before it.
        val older = """{"id":"o","type":"command_execution","threadId":"t","runId":null,"nodeId":null,"status":"completed","ordinal":0}"""
        assertBoth(ThreadHistoryMerge.mergeOlderPage(projection(secretItem, feedbackItem), HistoryPage(listOf(json(row(0, older))), null, false, emptyList(), 1)))
    }

    @Test fun liveEventsAddAndSettleRequests() {
        fun event(item: String) = json("""{"type":"turn-item.updated","threadId":"t","occurredAt":"2026-01-02T00:00:00Z","payload":$item}""")
        val first = """{"id":"a","type":"command_execution","threadId":"t","runId":null,"nodeId":null,"status":"completed","ordinal":1}"""
        val asked = ThreadEventApply.applyEvent(ThreadEventApply.applyEvent(projection(first), event(secretItem))!!, event(feedbackItem))!!
        assertBoth(asked)
        val saved = ThreadEventApply.applyEvent(asked, event(secretItem.replace("\"secretStatus\":\"pending\"", "\"secretStatus\":\"saved\"")))!!
        assertEquals(SecretRequestStatus.Saved, toolActivities(saved).single { it.kind == "secret_request" }.secretRequest?.status)
        assertEquals(3, toolActivities(saved).size)
    }

    @Test fun compactPayloadsRestoreRequests() {
        // Ids travel as table indexes and local turn items only inside their visible rows.
        fun compact(item: String, id: Int) = item.replace(Regex("^\\{\"id\":\"[^\"]+\",\"threadId\":\"t\",\"runId\":\"r\""), "{\"id\":$id,\"threadId\":0,\"runId\":3")
        val rows = listOf(compact(secretItem, 1) to 1, compact(feedbackItem, 2) to 2).mapIndexed { index, (item, id) ->
            """{"position":$index,"visibility":"local","sourceThreadId":0,"sourceItemId":$id,"item":$item}""" }.joinToString(",")
        val snapshot = json("""{"snapshotSequence":1,"turnItemsOmitLocalVisible":true,"ids":["t","s1","f1","r"],"projection":{"thread":{"id":"t"},"messages":[],"turnItems":[],"visibleTurnItems":[$rows]}}""")
        val decoded = ThreadWire.decodeSnapshot(snapshot).obj("projection")
        assertBoth(decoded)
        assertEquals(listOf("s1", "f1"), decoded.objects("turnItems").map { it.string("id") })
        val page = ThreadWire.decodeHistoryPage(json("""{"ids":["t","s1","f1","r"],"items":[$rows]}"""))
        assertBoth(json("""{"thread":{"id":"t"},"visibleTurnItems":${page["items"]}}"""))
    }

    @Test fun theDiskCacheKeepsRequests() {
        val window = CachedThreadWindow("env", "t", projection(secretItem, feedbackItem), 1_000)
        assertBoth(ThreadDiskCodec.decode(ThreadDiskCodec.encode(window)!!, "env", "t")!!.projection)
    }

    @Test fun aPendingSecretShowsInTheListAndNotifies() {
        val row = threadSummary(json("""{"id":"t","projectId":"p","title":"T","status":"waiting","latestRunId":"r","activityRunStatus":"waiting",
            "pendingRuntimeRequest":{"id":"s1","kind":"user_input","blocking":true,"userOnly":true,"createdAt":"2026-12-22T10:00:00Z"}}"""))
        assertEquals("user_input", row.pendingRequestKind)
        assertTrue(row.pendingRequestUserOnly)
        assertEquals("s1", row.pendingRequestId)
    }

    // Answers

    private class Fixture(requestTimeoutMillis: Long = 20_000) : AutoCloseable {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val client = T3Client(scope, requestTimeoutMillis = requestTimeoutMillis)
        val server = MockWebServer()
        val calls = CopyOnWriteArrayList<Pair<String, JsonObject>>()
        /** Exit cause per answer; null succeeds, [SILENT] never answers. */
        @Volatile var failure: String? = null
        /** Whether a thread's snapshot arrives; without it the thread is open but not fresh. */
        @Volatile var threadLoads = true
        private val config = """{"providers":[],"environment":{"capabilities":{}},"settings":{}}"""
        init {
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when {
                    request.path == "/.well-known/t3/environment" -> body("""{"environmentId":"env","orchestrationProtocolVersion":2}""")
                    request.path == "/api/auth/session" -> body("""{"authenticated":true,"permissions":["orchestration:read","orchestration:operate"]}""")
                    request.path == "/api/auth/websocket-ticket/rpc" -> body("""{"ticket":"rpc"}""")
                    request.path.orEmpty().startsWith("/ws?") -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val frame = EffectRpc.decode(text).single()
                            if (frame.string("_tag") != "Request") return
                            val id = frame.string("id")
                            fun exit(value: String) { webSocket.send("""{"_tag":"Exit","requestId":"$id","exit":$value}""") }
                            fun chunk(value: String) { webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[$value]}""") }
                            when (val tag = frame.string("tag")) {
                                "server.getConfig" -> exit("""{"_tag":"Success","value":$config}""")
                                "subscribeServerConfig" -> chunk("""{"version":1,"type":"snapshot","config":$config}""")
                                "orchestration.subscribeShell" -> chunk("""{"kind":"snapshot","snapshot":{"snapshotSequence":10,"projects":[],"threads":[{"id":"t","projectId":"p","title":"T"},{"id":"u","projectId":"p","title":"U"}]}},{"kind":"synchronized"}""")
                                "orchestration.subscribeThread" -> if (threadLoads) {
                                    val thread = frame.obj("payload").string("threadId")
                                    chunk("""{"kind":"snapshot","projection":{"thread":{"id":"$thread","projectId":"p"},"messages":[],"runs":[],"turnItems":[],"runtimeRequests":[]}},{"kind":"synchronized"}""")
                                }
                                "secrets.answerRequest", "agentFeedback.answerRequest" -> {
                                    calls += tag to frame.obj("payload")
                                    when (val cause = failure) { null -> exit("""{"_tag":"Success","value":{}}"""); SILENT -> Unit; else -> exit("""{"_tag":"Failure","cause":$cause}""") }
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
            client.connect(SavedEnvironment("env", "Fixture", server.url("/").toString(), "fake-bearer"))
            withTimeout(30_000) { client.state.first { it.canWriteThreads } }
        }
        suspend fun open(thread: String = "t") {
            client.selectThread(thread)
            withTimeout(30_000) { client.state.first { it.selectedThreadId == thread && it.canWrite } }
        }
        override fun close() { client.close(); scope.cancel(); server.shutdown() }
        companion object {
            const val SILENT = "silent"
            fun body(value: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(value)
            fun fail(tag: String, rest: String) = """[{"_tag":"Fail","error":{"_tag":"$tag",$rest}}]"""
        }
    }

    private val typed = "fake-secret-value"
    private suspend fun Fixture.save() = runCatching { client.answerSecretRequest("env", "t", "s1", SecretRequestAnswer.SaveValue(typed)) }.exceptionOrNull()
    private suspend fun Fixture.report() = runCatching { client.answerFeedbackRequest("env", "t", "f1", send = true, includeConversation = true) }.exceptionOrNull()
    private fun assertClean(error: Throwable?) { assertFalse("The typed value leaked into the exception", error!!.stackTraceToString().contains(typed)) }

    @Test fun answersCarryTheExactPayloadOnce() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect(); f.open()
            assertNull(f.save())
            f.client.answerSecretRequest("env", "t", "s1", SecretRequestAnswer.SaveFields(mapOf("user" to "me@example.com", "password" to typed)))
            f.client.answerSecretRequest("env", "t", "s1", SecretRequestAnswer.Decline)
            assertNull(f.report())
            f.client.answerFeedbackRequest("env", "t", "f1", send = false, includeConversation = false)
            assertEquals(listOf(
                "secrets.answerRequest" to json("""{"threadId":"t","turnItemId":"s1","answer":{"type":"save","secret":"$typed"}}"""),
                "secrets.answerRequest" to json("""{"threadId":"t","turnItemId":"s1","answer":{"type":"save","values":{"user":"me@example.com","password":"$typed"}}}"""),
                "secrets.answerRequest" to json("""{"threadId":"t","turnItemId":"s1","answer":{"type":"decline"}}"""),
                "agentFeedback.answerRequest" to json("""{"threadId":"t","turnItemId":"f1","answer":"send","includeConversation":true}"""),
                "agentFeedback.answerRequest" to json("""{"threadId":"t","turnItemId":"f1","answer":"decline","includeConversation":false}"""),
            ), f.calls.toList())
            assertFalse("State never holds a typed value", f.client.state.value.toString().contains(typed))
        }
    }

    @Test fun aRefusalShowsTheServersReasonAndKeepsTheSession() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect(); f.open()
            f.failure = Fixture.fail("SecretRequestError", "\"reason\":\"agent_stopped\"")
            val refused = f.save()
            assertTrue("$refused", refused is RequestAnswerRefused)
            assertEquals("The agent that asked has stopped, so this secret can't be used.", refused?.message)
            assertClean(refused)
            f.failure = Fixture.fail("EnvironmentAuthorizationError", "\"message\":\"Missing orchestration:operate\"")
            assertEquals("Missing orchestration:operate", f.save()?.message)
            f.failure = Fixture.fail("SecretRequestError", "\"reason\":\"something_new\"")
            assertEquals(SECRET_ANSWER_FAILED, f.save()?.message)
            f.failure = Fixture.fail("AgentFeedbackRequestError", "\"reason\":\"feedback_off\"")
            val report = f.report()
            assertTrue(report is RequestAnswerRefused)
            assertEquals("Agent feedback is off, so this report was not sent.", report?.message)
            assertEquals(4, f.calls.size)
            assertEquals(ConnectionStatus.Connected, f.client.state.value.connection)
        }
    }

    @Test fun everyWireReasonHasWords() {
        val secrets = listOf("load_failed", "not_found", "already_answered", "fields_mismatch", "agent_stopped", "store_failed", "reference_unreadable", "record_failed")
        for (reason in secrets) assertNotNull(reason, secretFailure(json("""{"_tag":"SecretRequestError","reason":"$reason"}""")))
        for (reason in listOf("load_failed", "not_found", "already_answered", "feedback_off", "record_failed"))
            assertNotNull(reason, feedbackFailure(json("""{"_tag":"AgentFeedbackRequestError","reason":"$reason"}""")))
        assertTrue(secretFailure(json("""{"_tag":"SecretRequestError","reason":"reference_unreadable","provider":"Vault"}"""))!!.contains("Vault"))
    }

    @Test fun defectsAndSilenceAreUnknownAndNeverResent() = runBlocking<Unit> {
        val causes = listOf("""[{"_tag":"Die","defect":"boom"}]""", Fixture.fail("SomethingNew", "\"message\":\"No\""), Fixture.SILENT)
        for (cause in causes) for (feedback in listOf(false, true)) {
            Fixture(requestTimeoutMillis = 2_000).use { f ->
                f.connect(); f.open()
                f.failure = cause
                val error = if (feedback) f.report() else f.save()
                assertTrue("$cause: $error", error is UncertainOutcomeException)
                assertClean(error)
                assertEquals("Sent once", 1, f.calls.size)
            }
        }
    }

    @Test fun nothingIsSentOfflineOrToAnotherMachine() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect(); f.open()
            val other = runCatching { f.client.answerSecretRequest("other", "t", "s1", SecretRequestAnswer.SaveValue(typed)) }.exceptionOrNull()
            assertNotNull(other); assertClean(other); assertFalse(other is UncertainOutcomeException)
            f.client.disconnect()
            val offline = f.save()
            assertNotNull(offline); assertClean(offline); assertFalse(offline is UncertainOutcomeException)
            assertNotNull(f.report())
            assertTrue(f.calls.isEmpty())
        }
    }

    @Test fun onlyTheOpenThreadTakesAnswers() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            for (open in listOf(null, "u")) {
                open?.let { f.open(it) }
                for (error in listOf(f.save(), f.report())) { assertNotNull(error); assertClean(error); assertFalse(error is UncertainOutcomeException) }
            }
            assertTrue(f.calls.isEmpty())
            assertEquals(ConnectionStatus.Connected, f.client.state.value.connection)
        }
    }

    @Test fun aThreadThatIsNotFreshTakesNoAnswer() = runBlocking<Unit> {
        Fixture().use { f ->
            f.threadLoads = false
            f.connect()
            f.client.selectThread("t")
            withTimeout(30_000) { f.client.state.first { it.selectedThreadId == "t" } }
            assertTrue("Thread writes alone are allowed", f.client.state.value.canWriteThreads)
            for (error in listOf(f.save(), f.report())) { assertNotNull(error); assertClean(error); assertFalse(error is UncertainOutcomeException) }
            assertTrue(f.calls.isEmpty())
        }
    }
}
