package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.protocol.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.mockwebserver.*
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.security.KeyPairGenerator
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.CopyOnWriteArrayList

/** One thing that reached (or left) a [ConnectHost], in order. [newConnection] marks the first request of a TCP connection. */
internal data class ConnectEvent(val name: String, val newConnection: Boolean = false)

/**
 * A fixture T3 host for connect tests: it records requests and subscriptions in arrival order, can hold the server config,
 * and answers the shell only when the test does. It talks HTTPS with [tls].
 */
internal class ConnectHost(val tls: Boolean = false) : AutoCloseable {
    val server = MockWebServer()
    val events = CopyOnWriteArrayList<ConnectEvent>()
    val requests = CopyOnWriteArrayList<RecordedRequest>()
    val shells = Channel<Shell>(Channel.UNLIMITED)
    val configs = Channel<Pair<WebSocket, String>>(Channel.UNLIMITED)
    val interrupts = Channel<String>(Channel.UNLIMITED)
    private val acks = Channel<String>(Channel.UNLIMITED)
    /** When true, `subscribeServerConfig` waits in [configs] for [answerConfig]. */
    @Volatile var holdConfig = false
    /** The server's own description: the credential-free descriptor, and the `environment` of the config unless [configEnvironment] is set. */
    @Volatile var descriptor = describe()
    @Volatile var configEnvironment: String? = null
    /** Answers a request instead of the host; null leaves it to the host. */
    @Volatile var intercept: (RecordedRequest) -> MockResponse? = { null }
    private val certificates = if (!tls) null else HeldCertificate.Builder().addSubjectAlternativeName("localhost").build().let { held ->
        HandshakeCertificates.Builder().heldCertificate(held).addTrustedCertificate(held.certificate).build()
    }

    class Shell(val socket: WebSocket, val id: String, val input: JsonObject) {
        val afterSequence get() = input["afterSequence"]?.jsonPrimitive?.longOrNull
    }

    init {
        certificates?.let { server.useHttps(it.sslSocketFactory(), false) }
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty().substringBefore("?")
                requests += request
                events += ConnectEvent(when (path) {
                    DESCRIPTOR_PATH -> "GET descriptor"
                    "/api/auth/session" -> "GET session"
                    "/api/auth/websocket-ticket/rpc" -> "POST ticket"
                    "/ws" -> "WS upgrade"
                    else -> "${request.method} $path"
                }, newConnection = request.sequenceNumber == 0)
                return intercept(request) ?: when (path) {
                    DESCRIPTOR_PATH -> json(descriptor)
                    "/api/auth/session" -> json("""{"authenticated":true,"permissions":["orchestration:read","orchestration:operate"]}""")
                    "/api/auth/websocket-ticket/rpc" -> json("""{"ticket":"fixture-ticket"}""")
                    "/ws" -> MockResponse().withWebSocketUpgrade(listener)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
    }

    /** The exit answering a request of this tag; null leaves it open. */
    @Volatile var answers: (String) -> String? = { null }
    private val listener get() = object : WebSocketListener() {
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
        override fun onMessage(webSocket: WebSocket, text: String) {
            val frame = EffectRpc.decode(text).single()
            val id = frame.string("id")
            when (frame.string("_tag")) {
                "Ack" -> { acks.trySend(frame.string("requestId")); return }
                "Interrupt" -> { interrupts.trySend(frame.string("requestId")); return }
                "Request" -> Unit
                else -> return
            }
            when (frame.string("tag")) {
                "subscribeServerConfig" -> {
                    events += ConnectEvent("SUB config")
                    if (holdConfig) configs.trySend(webSocket to id) else answerConfig(webSocket to id)
                }
                "orchestration.subscribeShell" -> { events += ConnectEvent("SUB shell"); shells.trySend(Shell(webSocket, id, frame.obj("payload"))) }
                else -> { events += ConnectEvent(frame.string("tag")); answers(frame.string("tag"))?.let { webSocket.send("""{"_tag":"Exit","requestId":"$id","exit":$it}""") } }
            }
        }
    }

    fun answerConfig(request: Pair<WebSocket, String>) {
        events += ConnectEvent("CONFIG answered")
        request.first.send("""{"_tag":"Chunk","requestId":"${request.second}","values":[{"version":1,"type":"snapshot","config":{"environment":${configEnvironment ?: descriptor},"providers":[]}}]}""")
    }

    /** Sends [values] on [shell] and waits until the client handled them. */
    suspend fun chunk(shell: Shell, values: String) {
        shell.socket.send("""{"_tag":"Chunk","requestId":"${shell.id}","values":[$values]}""")
        withTimeout(30_000) { while (acks.receive() != shell.id) {} }
    }
    /** The server ends [shell] on its side. */
    fun end(shell: Shell, exit: String = """{"_tag":"Success","value":null}""") { shell.socket.send("""{"_tag":"Exit","requestId":"${shell.id}","exit":$exit}""") }
    suspend fun nextShell() = withTimeout(30_000) { shells.receive() }
    suspend fun nextConfig() = withTimeout(30_000) { configs.receive() }
    fun count(name: String) = events.count { it.name == name }

    val url: String get() = server.url("/").toString()
    /** A new client stack (its own connection pool) that trusts this host. */
    fun http(): OkHttpClient = OkHttpClient.Builder()
        .apply { certificates?.let { sslSocketFactory(it.sslSocketFactory(), it.trustManager) } }
        .connectionPool(ConnectionPool()).build()
    fun environment(tokenType: AccessTokenType = AccessTokenType.Bearer) = SavedEnvironment("env", "Fixture", url, "fixture-token", tokenType = tokenType,
        accessTokenExpiresAtMillis = if (tokenType == AccessTokenType.DPoP) System.currentTimeMillis() + 3_600_000 else null)
    fun routes(kind: RouteKind) = listOf(EnvironmentRoute(kind, url, RouteSource.Paired))
    override fun close() { server.shutdown() }

    companion object {
        const val DESCRIPTOR_PATH = "/.well-known/t3/environment"
        /** Names the thread families a current server has, so its shell origin is known from the descriptor alone. */
        fun describe(version: String? = "1.2.3", migration: Int = 40, capabilities: String = """{"shellThreadFamilies":true}""") =
            """{"environmentId":"env","orchestrationProtocolVersion":2,${version?.let { """"serverVersion":"$it",""" }.orEmpty()}"databaseMigration":$migration,"capabilities":$capabilities}"""
        fun json(body: String, code: Int = 200) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)
        fun thread(id: String, title: String = id) = """{"id":"$id","projectId":"p","title":"$title","status":"idle"}"""
        fun updated(sequence: Int, id: String, title: String = id) = """{"kind":"thread.updated","sequence":$sequence,"location":"active","thread":${thread(id, title)}}"""
        fun snapshot(sequence: Int, vararg threads: String, extra: String = "") =
            """{"kind":"snapshot","snapshot":{"snapshotSequence":$sequence,"projects":[{"id":"p","title":"Project","workspaceRoot":"/fixture/p"}],"threads":[${threads.joinToString(",")}],"archivedThreads":[]$extra}}"""
        const val SYNCHRONIZED = """{"kind":"synchronized"}"""
        fun dpopKey(): DpopKey = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
            .let { JcaDpopKey(it.private, it.public as ECPublicKey) }
    }
}
