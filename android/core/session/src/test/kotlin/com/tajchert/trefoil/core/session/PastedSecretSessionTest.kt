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

/** `secrets.storePasted`: gated on the server's `pastedSecretFiles`, sent once, and no exception or state holds the key. */
class PastedSecretSessionTest {
    private class Fixture(flag: String = "\"pastedSecretFiles\":true,", requestTimeoutMillis: Long = 20_000) : AutoCloseable {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val client = T3Client(scope, requestTimeoutMillis = requestTimeoutMillis)
        val server = MockWebServer()
        val calls = CopyOnWriteArrayList<JsonObject>()
        @Volatile var success = """{"file":"/srv/secrets/files/one"}"""
        /** Exit cause per call; null succeeds, [SILENT] never answers. */
        @Volatile var failure: String? = null
        /** Whether a thread's snapshot arrives; without it the thread is open but not fresh. */
        @Volatile var threadLoads = true
        @Volatile private var configs: Pair<WebSocket, String>? = null
        private fun config(flag: String) = """{$flag"providers":[],"environment":{"capabilities":{}},"settings":{}}"""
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
                            when (frame.string("tag")) {
                                "server.getConfig" -> exit("""{"_tag":"Success","value":${config(flag)}}""")
                                "subscribeServerConfig" -> { configs = webSocket to id; chunk("""{"version":1,"type":"snapshot","config":${config(flag)}}""") }
                                "orchestration.subscribeShell" -> chunk("""{"kind":"snapshot","snapshot":{"snapshotSequence":10,"projects":[],"threads":[{"id":"t","projectId":"p","title":"T"},{"id":"u","projectId":"p","title":"U"}]}},{"kind":"synchronized"}""")
                                "orchestration.subscribeThread" -> if (threadLoads) {
                                    val thread = frame.obj("payload").string("threadId")
                                    chunk("""{"kind":"snapshot","projection":{"thread":{"id":"$thread","projectId":"p"},"messages":[],"runs":[],"turnItems":[],"runtimeRequests":[]}},{"kind":"synchronized"}""")
                                } else webSocket.send("""{"_tag":"Pong"}""") // The link is alive, only the thread is late.
                                "secrets.storePasted" -> {
                                    calls += frame.obj("payload")
                                    when (val cause = failure) { null -> exit("""{"_tag":"Success","value":$success}"""); SILENT -> Unit; else -> exit("""{"_tag":"Failure","cause":$cause}""") }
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
        /** A later config snapshot, as the server sends one when its settings change. */
        fun configure(flag: String) = configs!!.let { (socket, id) ->
            socket.send("""{"_tag":"Chunk","requestId":"$id","values":[{"version":1,"type":"snapshot","config":${config(flag)}}]}""") }
        override fun close() { client.close(); scope.cancel(); server.shutdown() }
        companion object {
            const val SILENT = "silent"
            fun body(value: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(value)
            fun fail(tag: String, rest: String) = """[{"_tag":"Fail","error":{"_tag":"$tag",$rest}}]"""
        }
    }

    private val key = "fake-pasted-value"
    private suspend fun Fixture.store(environmentId: String = "env") = runCatching { client.storePastedSecret(environmentId, "t", key) }
    private fun assertClean(error: Throwable?) { assertFalse("The key leaked into the exception", error!!.stackTraceToString().contains(key)) }

    @Test fun aKeyIsStoredOnceWithTheExactPayload() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect(); f.open()
            assertTrue(f.client.state.value.pastedSecretFilesSupported)
            assertEquals("/srv/secrets/files/one", f.store().getOrThrow())
            assertEquals(listOf(Json.parseToJsonElement("""{"threadId":"t","value":"$key"}""")), f.calls.toList())
            assertFalse(f.client.state.value.toString().contains(key))
        }
    }

    @Test fun aRefusalShowsTheServersReasonAndKeepsTheSession() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect(); f.open()
            for ((cause, words) in listOf(
                Fixture.fail("SecretRequestError", "\"reason\":\"store_failed\"") to secretFailure(Json.parseToJsonElement("""{"_tag":"SecretRequestError","reason":"store_failed"}""").jsonObject),
                Fixture.fail("SecretRequestError", "\"reason\":\"something_new\"") to PASTED_SECRET_FAILED,
                Fixture.fail("EnvironmentAuthorizationError", "\"message\":\"Missing orchestration:operate\"") to "Missing orchestration:operate",
            )) {
                f.failure = cause
                val refused = f.store().exceptionOrNull()
                assertTrue("$refused", refused is PastedSecretRefused)
                assertEquals(words, refused?.message)
                assertClean(refused)
            }
            assertEquals(3, f.calls.size)
            assertEquals(ConnectionStatus.Connected, f.client.state.value.connection)
        }
    }

    @Test fun defectsSilenceAndAReplyWithoutAFileAreUnknownAndNeverResent() = runBlocking<Unit> {
        for (cause in listOf("""[{"_tag":"Die","defect":"boom"}]""", Fixture.fail("SomethingNew", "\"message\":\"No\""), Fixture.SILENT, null)) {
            Fixture(requestTimeoutMillis = 2_000).use { f ->
                f.connect(); f.open()
                f.failure = cause
                f.success = "{}"
                val error = f.store().exceptionOrNull()
                assertTrue("$cause: $error", error is UncertainOutcomeException)
                assertClean(error)
                assertEquals("Sent once", 1, f.calls.size)
            }
        }
    }

    @Test fun nothingIsSentWithoutTheFlag() = runBlocking<Unit> {
        for (flag in listOf("", "\"pastedSecretFiles\":false,", "\"pastedSecretFiles\":\"true\",")) {
            Fixture(flag).use { f ->
                f.connect(); f.open()
                assertFalse(flag, f.client.state.value.pastedSecretFilesSupported)
                val error = f.store().exceptionOrNull()
                assertTrue("$error", error is PastedSecretRefused)
                assertClean(error)
                assertTrue(f.calls.isEmpty())
            }
        }
    }

    @Test fun nothingIsSentOfflineOrToAnotherMachine() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect(); f.open()
            val other = f.store("other").exceptionOrNull()
            assertClean(other); assertFalse(other is UncertainOutcomeException)
            f.client.disconnect()
            val offline = f.store().exceptionOrNull()
            assertClean(offline); assertFalse(offline is UncertainOutcomeException)
            assertTrue(f.calls.isEmpty())
        }
    }

    @Test fun onlyTheOpenAndFreshThreadStoresAKey() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            for (open in listOf(null, "u")) {
                open?.let { f.open(it) }
                val error = f.store().exceptionOrNull()
                assertClean(error); assertFalse("$error", error is UncertainOutcomeException)
            }
            f.threadLoads = false
            f.client.selectThread("t")
            withTimeout(30_000) { f.client.state.first { it.selectedThreadId == "t" } }
            val stale = f.store().exceptionOrNull()
            assertClean(stale); assertFalse("$stale", stale is UncertainOutcomeException)
            assertTrue(f.calls.isEmpty())
            assertEquals(f.client.state.value.error, ConnectionStatus.Connected, f.client.state.value.connection)
        }
    }

    @Test fun supportFollowsLaterConfigSnapshotsAndEndsWithTheConnection() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            f.configure("")
            withTimeout(30_000) { f.client.state.first { !it.pastedSecretFilesSupported } }
            f.configure("\"pastedSecretFiles\":true,")
            withTimeout(30_000) { f.client.state.first { it.pastedSecretFilesSupported } }
            f.client.disconnect()
            assertFalse(f.client.state.value.pastedSecretFilesSupported)
        }
    }
}
