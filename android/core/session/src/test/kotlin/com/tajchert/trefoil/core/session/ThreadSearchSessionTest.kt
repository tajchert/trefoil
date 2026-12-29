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

class ThreadSearchSessionTest {
    @get:Rule val timeout: Timeout = Timeout.seconds(120)
    private val cut = "2026-11-01T00:00:00Z"
    private fun obj(text: String) = Json.parseToJsonElement(text).jsonObject

    private class Request(val socket: WebSocket, val id: String, val tag: String, val payload: JsonObject) {
        fun succeed(value: String) { socket.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Success","value":$value}}""") }
        fun fail(cause: String) { socket.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Failure","cause":[$cause]}}""") }
    }

    /** Answers the connect; the test answers searches, family reads and thread subscriptions itself. */
    private class SearchServer(val slim: Boolean, val find: String) : okhttp3.mockwebserver.Dispatcher() {
        val shells = Channel<Request>(Channel.UNLIMITED)
        val requests = Channel<Request>(Channel.UNLIMITED)
        private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
        override fun dispatch(request: RecordedRequest): MockResponse = when {
            request.path == "/.well-known/t3/environment" -> json("""{"environmentId":"env","orchestrationProtocolVersion":2,"capabilities":{${if (slim) """"shellThreadFamilies":true,"shellOlderSettled":true""" else ""}}}""")
            request.path == "/api/auth/session" -> json("""{"authenticated":true,"permissions":["orchestration:read","orchestration:operate"]}""")
            request.path.orEmpty().startsWith("/api/auth/websocket-ticket") -> json("""{"ticket":"fixture"}""")
            request.path.orEmpty().startsWith("/ws?") -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val frame = EffectRpc.decode(text).single()
                    if (frame.string("_tag") != "Request") return
                    val call = Request(webSocket, frame.string("id"), frame.string("tag"), frame.obj("payload"))
                    when (call.tag) {
                        "subscribeServerConfig" -> webSocket.send("""{"_tag":"Chunk","requestId":"${call.id}","values":[{"version":1,"type":"snapshot","config":{"providers":[]$find}}]}""")
                        "orchestration.subscribeShell" -> shells.trySend(call)
                        "orchestration.searchThreads", "orchestration.searchThread", "orchestration.getThreadFamily", "orchestration.subscribeThread" -> requests.trySend(call)
                        else -> Unit
                    }
                }
            })
            else -> MockResponse().setResponseCode(404)
        }
        suspend fun next(tag: String): Request = withTimeout(30_000) { var call = requests.receive(); while (call.tag != tag) call = requests.receive(); call }
        suspend fun none(tag: String) { delay(200); while (true) assertNotEquals(tag, (requests.tryReceive().getOrNull() ?: return).tag) }
    }

    private fun onServer(slim: Boolean = false, find: String = ""","threadFind":true,"threadFindServerSkills":true""", findTimeout: Long = 60_000, test: suspend CoroutineScope.(T3Client, SearchServer, Request) -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = T3Client(scope, threadFindTimeoutMillis = findTimeout)
        val fake = SearchServer(slim, find)
        val server = MockWebServer().apply { dispatcher = fake; start() }
        try {
            client.connect(SavedEnvironment("env", "Fixture", server.url("/").toString(), "fixture-token"))
            val shell = withTimeout(30_000) { fake.shells.receive() }
            val older = if (slim) ""","olderSettled":{"before":"$cut","asOfSequence":10,"counts":[{"projectId":"p","count":3}]}""" else ""
            shell.socket.send("""{"_tag":"Chunk","requestId":"${shell.id}","values":[{"kind":"snapshot","snapshot":{"snapshotSequence":10,"projects":[{"id":"p","title":"Project"}],"threads":[{"id":"open","projectId":"p","title":"Open"},{"id":"other","projectId":"p","title":"Other"}]$older}}, {"kind":"synchronized"}]}""")
            withTimeout(30_000) { client.state.first { it.shellLive && it.connection == ConnectionStatus.Connected } }
            test(client, fake, shell)
        } finally { client.close(); scope.cancel(); server.shutdown() }
    }
    private suspend fun failure(block: suspend () -> Any): ThreadSearchException =
        try { block(); throw AssertionError("Expected a ThreadSearchException") } catch (error: ThreadSearchException) { error }

    @Test fun matchesParseTolerantly() {
        val matches = messageSearchMatches(obj("""{"matches":[
            {"threadId":"t","projectId":"p","source":"user","snippet":"needle","messageCreatedAt":"$cut","quality":1.25,"hits":2,"messageId":"m","later":1},
            {"threadId":"t2","projectId":"p","source":"assistant","snippet":"needle","messageCreatedAt":null},
            {"threadId":"t3","projectId":"p","source":"system","snippet":"x"}, {"threadId":"t4"}, 7]}"""))!!
        assertEquals(listOf(
            MessageSearchMatch("t", "p", MessageSearchSource.User, "needle", cut, 1.25, "m"),
            MessageSearchMatch("t2", "p", MessageSearchSource.Assistant, "needle"),
        ), matches)
        assertNull(messageSearchMatches(obj("{}")))
    }

    @Test fun findRepliesParseStrictly() {
        assertEquals(ThreadFindResult(3, 1, ThreadFindMatch("m", null, 2)), threadFindResult(obj("""{"snapshotSequence":1,"totalMatches":3,"activeIndex":1,"match":{"entryId":"m","runId":null,"occurrence":2}}""")))
        assertEquals(ThreadFindResult(0, 0, null), threadFindResult(obj("""{"totalMatches":0,"activeIndex":0,"match":null}""")))
        assertNull(threadFindResult(obj("""{"activeIndex":0,"match":null}""")))
        assertNull(threadFindResult(obj("""{"totalMatches":1,"activeIndex":0,"match":{"entryId":"m"}}""")))
        assertNull(threadFindResult(JsonNull))
    }

    @Test fun anUnknownMethodIsReadFromEitherDefectForm() {
        fun unknown(cause: String) = exitUnknownMethod(obj("""{"_tag":"Failure","cause":$cause}"""))
        assertTrue(unknown("""[{"_tag":"Die","defect":"Unknown request tag: x"}]"""))
        assertTrue(unknown("""[{"_tag":"Die","defect":{"name":"Error","message":"Unknown request tag: x"}}]"""))
        assertTrue(unknown("""{"_tag":"Die","defect":{"message":"Unknown request tag: x"}}"""))
        assertFalse(unknown("""[{"_tag":"Die","defect":{"message":"boom"}}]"""))
        assertFalse(unknown("""[{"_tag":"Die","defect":{"message":7}},{"_tag":"Die","defect":null},{"_tag":"Die"}]"""))
        assertFalse(unknown("""[{"_tag":"Fail","error":{"message":"Unknown request tag: x"}}]"""))
    }

    @Test fun textIsCutToTheServersLimits() {
        assertEquals("a b", wireSearchQuery("  a b \n"))
        assertEquals(200, wireSearchQuery("x".repeat(300)).length)
        assertEquals("No half emoji", "x".repeat(199), wireSearchQuery("x".repeat(199) + "🚀"))
        val near = threadFindPayload("t", "q", ThreadFindStart("m", 0, ThreadFindNear("a" + "b".repeat(256), "c".repeat(256) + "d")), 0, true, true).obj("start").obj("near")
        assertEquals("b".repeat(256), near.string("before"))
        assertEquals("c".repeat(256), near.string("after"))
    }

    @Test fun aCompleteShellSearchesMessagesOnly() = onServer { client, server, _ ->
        val search = async { client.searchMessages("env", "  needle ", "p") }
        val request = server.next("orchestration.searchThreads")
        assertEquals(obj("""{"query":"needle","limit":50,"projectIds":["p"]}"""), request.payload)
        request.succeed("""{"matches":[{"threadId":"other","projectId":"p","source":"user","snippet":"a needle","messageCreatedAt":null},{"threadId":"far","projectId":"q","source":"user","snippet":"a needle","messageCreatedAt":null}]}""")
        assertEquals("Older servers ignore projectIds", listOf("other"), search.await().matches.map { it.threadId })
        // Nothing the server could search for.
        assertEquals(MessageSearchResult(emptyList()), client.searchMessages("env", "ci"))
        assertEquals(MessageSearchResult(emptyList()), client.searchMessages("env", " "))
        server.none("orchestration.searchThreads")
    }

    @Test fun aSlimShellAlsoReturnsOlderRowsWithoutListingThem() = onServer(slim = true) { client, server, shell ->
        val before = client.state.value
        val search = async { client.searchMessages("env", "needle") }
        val request = server.next("orchestration.searchThreads")
        assertEquals(obj("""{"query":"needle","limit":50,"olderSettledBefore":"$cut"}"""), request.payload)
        // `other` is removed while the search runs: its row in the reply is stale.
        shell.socket.send("""{"_tag":"Chunk","requestId":"${shell.id}","values":[{"kind":"thread.removed","sequence":11,"location":"active","threadId":"other"}]}""")
        withTimeout(30_000) { client.state.first { state -> state.threads.none { it.id == "other" } } }
        fun row(id: String) = """{"id":"$id","projectId":"p","title":"Row $id","settledOverride":"settled","settledAt":"2026-10-01T00:00:00Z"}"""
        request.succeed("""{"matches":[{"threadId":"old","projectId":"p","source":"assistant","snippet":"needle","messageCreatedAt":null}],"snapshotSequence":10,"threads":[${row("old")},${row("open")},${row("other")}]}""")
        val result = search.await()
        assertEquals(listOf("old" to "Row old"), result.threads.map { it.id to it.title })
        assertEquals("2026-10-01T00:00:00Z", result.threads.single().settledAt)
        assertEquals(listOf("open"), client.state.value.threads.map { it.id })
        assertEquals(before.olderSettled!!.pages, client.state.value.olderSettled!!.pages)

        val titles = async { client.searchMessages("env", "ci") }
        val short = server.next("orchestration.searchThreads")
        assertEquals(obj("""{"query":"ci","limit":50,"olderSettledBefore":"$cut","titlesOnly":true}"""), short.payload)
        short.succeed("""{"matches":[],"threads":[${row("old")}]}""")
        assertEquals(listOf("old"), titles.await().threads.map { it.id })
    }

    @Test fun aReturnedOlderThreadOpens() = onServer(slim = true) { client, server, _ ->
        for ((from, id) in listOf(null to "old", "old" to "older")) {
            assertEquals(from, client.state.value.selectedThreadId)
            client.selectThread(id)
            // The family read and the subscription go out together, in either order.
            val calls = withTimeout(30_000) { listOf(server.requests.receive(), server.requests.receive()) }
            assertEquals(setOf("orchestration.getThreadFamily", "orchestration.subscribeThread"), calls.map { it.tag }.toSet())
            assertEquals(listOf(id, id), calls.map { it.payload.string("threadId") })
            val family = calls.first { it.tag == "orchestration.getThreadFamily" }
            family.succeed("""{"snapshotSequence":11,"threads":[{"id":"$id","projectId":"p","title":"Old","settledOverride":"settled","settledAt":"2026-10-01T00:00:00Z"}]}""")
            withTimeout(30_000) { client.state.first { state -> state.selectedThreadId == id && state.threads.any { it.id == id } } }
        }
    }

    @Test fun findSendsItsPlaceAndReadsTheHit() = onServer { client, server, _ ->
        assertTrue(client.state.value.threadFindSupported)
        val first = async { client.findInThread("env", "open", " needle ") }
        val plain = server.next("orchestration.searchThread")
        assertEquals(obj("""{"threadId":"open","query":"needle","theme":"dark"}"""), plain.payload)
        plain.succeed("""{"complete":true,"snapshotSequence":10,"totalMatches":4,"activeIndex":0,"match":{"entryId":"m1","runId":"r","occurrence":0}}""")
        assertEquals(ThreadFindResult(4, 0, ThreadFindMatch("m1", "r", 0)), first.await())
        val next = async { client.findInThread("env", "open", "needle", ThreadFindStart("m1", 2, ThreadFindNear("a ", " b")), offset = -1, dark = false) }
        val placed = server.next("orchestration.searchThread")
        assertEquals(obj("""{"threadId":"open","query":"needle","theme":"light","start":{"entryId":"m1","occurrence":2,"near":{"before":"a ","after":" b"}},"offset":-1}"""), placed.payload)
        placed.succeed("""{"snapshotSequence":10,"totalMatches":0,"activeIndex":0,"match":null}""")
        assertEquals(ThreadFindResult(0, 0, null), next.await())
        assertEquals(ThreadFindResult(0, 0, null), client.findInThread("env", "open", "  "))
        server.none("orchestration.searchThread")
    }

    @Test fun findSendsNoSkillsToServersThatDoNotNameThem() = onServer(find = ""","threadFind":true,"threadFindServerSkills":"true"""") { client, server, _ ->
        val find = async { client.findInThread("env", "open", "needle") }
        val request = server.next("orchestration.searchThread")
        assertEquals(JsonArray(emptyList()), request.payload["skills"])
        request.succeed("""{"totalMatches":0,"activeIndex":0,"match":null}""")
        find.await()
    }

    @Test fun findNeedsTheCapability() = onServer(find = ""","threadFind":"true"""") { client, server, _ ->
        assertFalse(client.state.value.threadFindSupported)
        assertEquals(ThreadSearchFailure.Unsupported, failure { client.findInThread("env", "open", "needle") }.failure)
        server.none("orchestration.searchThread")
    }

    @Test fun failuresAreTypedAndNeverNameTheQuery() = onServer(findTimeout = 300) { client, server, _ ->
        suspend fun search(answer: (Request) -> Unit): ThreadSearchException = coroutineScope {
            val search = async { failure { client.searchMessages("env", "needle") } }
            answer(server.next("orchestration.searchThreads"))
            search.await()
        }
        val errors = listOf(
            ThreadSearchFailure.Unsupported to search { it.fail("""{"_tag":"Die","defect":"Unknown request tag: orchestration.searchThreads"}""") },
            ThreadSearchFailure.Failed to search { it.fail("""{"_tag":"Die","defect":"boom needle"}""") },
            ThreadSearchFailure.Failed to search { it.fail("""{"_tag":"Fail","error":{"_tag":"OrchestrationSearchThreadsError","message":"needle"}}""") },
            ThreadSearchFailure.Failed to search { it.succeed("[]") },
            ThreadSearchFailure.Failed to failure { client.findInThread("env", "open", "needle") },
            ThreadSearchFailure.Offline to failure { client.searchMessages("elsewhere", "needle") },
            ThreadSearchFailure.Offline to failure { client.findInThread("elsewhere", "open", "needle") },
        )
        for ((expected, error) in errors) {
            assertEquals(expected, error.failure)
            assertFalse(error.message!!.contains("needle"))
            assertNull(error.cause)
        }
        assertEquals("The session goes on", ConnectionStatus.Connected, client.state.value.connection)
        assertNull(client.state.value.error)
    }

    @Test fun aDisconnectClearsFindAndDropsTheAnswer() = onServer { client, server, _ ->
        val search = async { failure { client.searchMessages("env", "needle") } }
        val find = async { failure { client.findInThread("env", "open", "needle") } }
        server.next("orchestration.searchThreads"); server.next("orchestration.searchThread")
        client.disconnect()
        assertEquals(ThreadSearchFailure.Offline, withTimeout(10_000) { search.await() }.failure)
        assertEquals(ThreadSearchFailure.Offline, withTimeout(10_000) { find.await() }.failure)
        assertFalse(client.state.value.threadFindSupported)
        assertEquals(ThreadSearchFailure.Offline, failure { client.findInThread("env", "open", "needle") }.failure)
    }
}
