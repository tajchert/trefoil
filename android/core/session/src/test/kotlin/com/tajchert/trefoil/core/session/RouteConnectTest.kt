package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.mockwebserver.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Multi-route connect, route hints and preflight against isolated fixture hosts (no real threads). */
class RouteConnectTest {
    /** A hang fails in seconds instead of parking the test worker. */
    @get:Rule val timeout: Timeout = Timeout.seconds(120)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val servers = mutableListOf<MockWebServer>()
    private val clients = mutableListOf<T3Client>()

    @After fun stop() {
        clients.forEach { it.close() }
        scope.cancel()
        servers.forEach { runCatching { it.shutdown() } }
    }

    /** A fixture T3 host answering by path; records every request so tests can check where the bearer went. */
    private inner class Host(
        val environmentId: String = "env-1",
        val session: MockResponse = json("""{"authenticated":true,"permissions":["orchestration:operate"]}"""),
        val linkState: () -> MockResponse = { json("", 404) },
        val config: String = """{"providers":[]}""",
        val descriptor: () -> MockResponse = { json("""{"environmentId":"$environmentId","orchestrationProtocolVersion":2}""") },
    ) {
        val server = MockWebServer().also { servers += it }
        val requests = CopyOnWriteArrayList<RecordedRequest>()
        val socket = CompletableDeferred<WebSocket>()
        val configStream = CompletableDeferred<String>()
        val dispatched = Channel<String>(Channel.UNLIMITED)
        @Volatile var answerDispatch = true
        /** A stalled socket: still open, but this host sends nothing on it (no pong, reply or chunk). */
        @Volatile var stalled = false
        @Volatile var answerPings = true
        val pings = java.util.concurrent.atomic.AtomicInteger()
        /** Each ping's number, sent after any pong for it went out. */
        val pingsSeen = Channel<Int>(Channel.UNLIMITED)
        /** The requestId of every Ack the client sent. */
        val acks = CopyOnWriteArrayList<String>()
        /** The query of the last `/ws` upgrade. */
        val upgrade: HttpUrl get() = requests.last { it.path.orEmpty().startsWith("/ws?") }.requestUrl!!
        init {
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requests += request
                    val path = request.path.orEmpty()
                    return when {
                        path == "/.well-known/t3/environment" -> descriptor()
                        path == "/api/auth/session" -> session
                        path.startsWith("/api/auth/websocket-ticket") -> json("""{"ticket":"fixture-ticket"}""")
                        path == "/api/connect/link-state" -> linkState()
                        path.startsWith("/ws?") -> MockResponse().withWebSocketUpgrade(listener)
                        else -> json("", 404)
                    }
                }
            }
            server.start()
        }
        val url: String get() = server.url("/").toString()
        fun route(kind: RouteKind, source: RouteSource = RouteSource.Learned) = EnvironmentRoute(kind, url, source)
        fun tokenSent() = requests.any { it.getHeader("Authorization") != null }
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { socket.complete(webSocket) }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val frame = EffectRpc.decode(text).single()
                if (frame.string("_tag") == "Ping") {
                    val number = pings.incrementAndGet()
                    if (answerPings && !stalled) webSocket.send("""{"_tag":"Pong"}""")
                    pingsSeen.trySend(number); return
                }
                if (frame.string("_tag") == "Ack") { acks += frame.string("requestId"); return }
                if (stalled) { if (frame.string("tag") == "orchestration.dispatchCommand") dispatched.trySend(frame.string("id")); return }
                if (frame.string("_tag") != "Request") return
                val id = frame.string("id")
                when (frame.string("tag")) {
                    "server.getConfig" -> webSocket.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Success","value":$config}}""")
                    // Thread "t" is listed: the client drops a selection that a synchronized shell does not list, so a
                    // shell that synchronized before or after selectThread("t") would otherwise race the tests.
                    "orchestration.subscribeShell" -> webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[{"kind":"snapshot","snapshot":{"projects":[],"threads":[{"id":"t","projectId":"p","title":"Fixture thread"}]}},{"kind":"synchronized"}]}""")
                    // The first snapshot is the connection's config; tests send later events on the stream.
                    "subscribeServerConfig" -> { webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[{"version":1,"type":"snapshot","config":$config}]}"""); configStream.complete(id) }
                    "orchestration.subscribeThread" -> webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[{"kind":"snapshot","projection":{"thread":{"id":"t"},"messages":[],"runs":[],"turnItems":[],"runtimeRequests":[]}},{"kind":"synchronized"}]}""")
                    "orchestration.dispatchCommand" -> {
                        dispatched.trySend(id)
                        if (answerDispatch) webSocket.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Success","value":{"sequence":1}}}""")
                    }
                }
            }
        }
    }

    private fun json(body: String, code: Int = 200) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)
    /**
     * The default route timeout only bounds a probe of a host that answers, so it is generous: a 2 s bound made `connect`
     * fail under machine load. Tests about a silent route pass their own short [timeout].
     */
    private fun client(timeout: Long = 30_000, settle: Long = 10_000, heartbeat: Long = 15_000, probeTimeout: Long = 15_000) =
        T3Client(scope, routeTimeoutMillis = { timeout }, directEndpointsSettleMillis = settle, heartbeatIntervalMillis = heartbeat, socketProbeTimeoutMillis = probeTimeout).also { clients += it }
    private fun environment(baseUrl: String) = SavedEnvironment("env-1", "Test", baseUrl, "fixture-token")
    private fun refusedUrl(): String { val dead = MockWebServer(); dead.start(); val url = dead.url("/").toString(); dead.shutdown(); return url }

    @Test fun bestRankedVerifiedRouteWinsAndOnlyItGetsTheToken() = runBlocking {
        val lan = Host(); val tunnel = Host()
        val client = client()
        val routes = listOf(EnvironmentRoute(RouteKind.Lan, refusedUrl(), RouteSource.Paired), lan.route(RouteKind.Tailnet), tunnel.route(RouteKind.Tunnel))
        client.connect(environment(routes.first().baseUrl), routes)
        assertEquals(ConnectionStatus.Connected, client.state.value.connection)
        assertEquals(routes[1], client.state.value.activeRoute)
        assertEquals("The saved environment keeps its paired address", routes.first().baseUrl, client.state.value.environment?.baseUrl)
        assertTrue(lan.requests.any { it.path == "/api/auth/session" && it.getHeader("Authorization") == "Bearer fixture-token" })
        assertFalse("A later route only ever sees the credential-free descriptor", tunnel.tokenSent())
        assertTrue(tunnel.requests.all { it.path == "/.well-known/t3/environment" })
    }

    private fun delayed(environmentId: String, millis: Long): () -> MockResponse = {
        json("""{"environmentId":"$environmentId","orchestrationProtocolVersion":2}""").setHeadersDelay(millis, TimeUnit.MILLISECONDS)
    }

    @Test fun silentBetterRouteDoesNotHoldAVerifiedOneForItsTimeout() = runBlocking {
        val silent = Host(descriptor = { MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE) }); val tunnel = Host()
        val client = client(timeout = 5_000)
        val started = System.nanoTime()
        client.connect(environment(silent.url), listOf(silent.route(RouteKind.Lan, RouteSource.Paired), tunnel.route(RouteKind.Tunnel)))
        val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        assertEquals(RouteKind.Tunnel, client.state.value.activeRoute?.kind)
        assertTrue("Settles after the head start, not the 5 s timeout ($elapsed ms)", elapsed in ROUTE_HEAD_START_MS until 3_000)
        assertFalse(silent.tokenSent())
    }

    @Test fun betterRouteAnsweringWithinTheHeadStartWins() = runBlocking {
        val lan = Host(descriptor = delayed("env-1", 150)); val tunnel = Host()
        val client = client(timeout = 5_000)
        client.connect(environment(lan.url), listOf(lan.route(RouteKind.Lan, RouteSource.Paired), tunnel.route(RouteKind.Tunnel)))
        assertEquals(RouteKind.Lan, client.state.value.activeRoute?.kind)
        assertTrue(lan.tokenSent())
        assertFalse("The faster but worse route never gets the token", tunnel.tokenSent())
    }

    @Test fun betterRouteAnsweringAfterTheHeadStartLoses() = runBlocking {
        val lan = Host(descriptor = delayed("env-1", ROUTE_HEAD_START_MS + 1_500)); val tunnel = Host()
        val client = client(timeout = 5_000)
        client.connect(environment(lan.url), listOf(lan.route(RouteKind.Lan, RouteSource.Paired), tunnel.route(RouteKind.Tunnel)))
        assertEquals(RouteKind.Tunnel, client.state.value.activeRoute?.kind)
        delay(2_000)
        assertFalse("The cancelled loser never gets the token", lan.tokenSent())
    }

    private suspend fun T3Client.connectMillis(vararg routes: EnvironmentRoute): Long {
        val started = System.nanoTime()
        connect(environment(routes.first().baseUrl), routes.toList())
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
    }

    /** The head start is far beyond the test's own limit, so ending at all means the farther route's answer cut it short. */
    @Test fun aFartherDirectRouteCutsTheWaitForASilentLan() = runBlocking {
        for (kind in listOf(RouteKind.Tailnet, RouteKind.Public)) {
            val lan = Host(descriptor = { noAnswer }); val farther = Host()
            val client = T3Client(scope, routeTimeoutMillis = { 600_000 }, headStartMillis = { 600_000 }).also { clients += it }
            val elapsed = client.connectMillis(lan.route(RouteKind.Lan), farther.route(kind))
            assertEquals(kind, client.state.value.activeRoute?.kind)
            assertTrue("The LAN still gets its grace ($elapsed ms)", elapsed >= SILENT_ROUTE_GRACE_MS)
            assertFalse(lan.tokenSent())
        }
    }

    @Test fun aLanAnsweringWithinTheGraceStillWins() = runBlocking {
        val fartherAnswered = CountDownLatch(1)
        val lan = Host(descriptor = { fartherAnswered.await(); json("""{"environmentId":"env-1","orchestrationProtocolVersion":2}""") })
        val tailnet = Host(descriptor = { fartherAnswered.countDown(); json("""{"environmentId":"env-1","orchestrationProtocolVersion":2}""") })
        val client = T3Client(scope, routeTimeoutMillis = { 30_000 }).also { clients += it }
        client.connectMillis(lan.route(RouteKind.Lan), tailnet.route(RouteKind.Tailnet))
        assertEquals(RouteKind.Lan, client.state.value.activeRoute?.kind)
        assertFalse(tailnet.tokenSent())
    }

    @Test fun aTunnelAnswerOrASilentTailnetKeepsTheWholeHeadStart() = runBlocking {
        for ((better, answering) in listOf(RouteKind.Lan to RouteKind.Tunnel, RouteKind.Tailnet to RouteKind.Public)) {
            val silent = Host(descriptor = { noAnswer }); val other = Host()
            val client = T3Client(scope, routeTimeoutMillis = { 30_000 }, headStartMillis = { 1_000 }).also { clients += it }
            val elapsed = client.connectMillis(silent.route(better), other.route(answering))
            assertEquals(answering, client.state.value.activeRoute?.kind)
            assertTrue("$better waited for only $elapsed ms", elapsed >= 1_000)
        }
    }

    @Test fun theHeadStartCountsFromTheStartOfTheConnect() = runBlocking {
        val silent = Host(descriptor = { noAnswer }); val tunnel = Host(descriptor = delayed("env-1", 1_500))
        val client = T3Client(scope, routeTimeoutMillis = { 30_000 }, headStartMillis = { 1_500 }).also { clients += it }
        val elapsed = client.connectMillis(silent.route(RouteKind.Lan), tunnel.route(RouteKind.Tunnel))
        assertEquals(RouteKind.Tunnel, client.state.value.activeRoute?.kind)
        assertTrue("No second head start after the tunnel's answer ($elapsed ms)", elapsed in 1_500 until 2_900)
    }

    @Test fun aLanCutShortIsRememberedAsSilent() = runBlocking {
        val lan = Host(descriptor = { noAnswer }); val tailnet = Host()
        val starts = HeadStarts(millis = 10_000)
        val client = T3Client(scope, routeTimeoutMillis = { 30_000 }, headStartMillis = starts).also { clients += it }
        client.connectMillis(lan.route(RouteKind.Lan), tailnet.route(RouteKind.Tailnet))
        assertEquals(setOf(false), starts.take())
        client.connectMillis(lan.route(RouteKind.Lan), tailnet.route(RouteKind.Tailnet))
        assertEquals(setOf(true), starts.take())
    }

    /** The head starts a connect asked for: true when every better route still running was silent before. */
    private class HeadStarts(@Volatile var millis: Long = 50) : (Boolean) -> Long {
        private val asked = CopyOnWriteArrayList<Boolean>()
        override fun invoke(silentBefore: Boolean): Long { asked += silentBefore; return millis }
        fun take(): Set<Boolean> = asked.toSet().also { asked.clear() }
    }
    private val noAnswer get() = MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)

    @Test fun aRouteSilentInTheLastConnectGetsAShortHeadStartUntilItAnswersOrTheNetworkChanges() = runBlocking {
        assertEquals(500L, routeHeadStartMillis(silentBefore = false)); assertEquals(100L, routeHeadStartMillis(silentBefore = true))
        val gone = java.util.concurrent.atomic.AtomicBoolean(true)
        val lan = Host(descriptor = { if (gone.get()) noAnswer else json("""{"environmentId":"env-1","orchestrationProtocolVersion":2}""") })
        val tunnel = Host()
        val starts = HeadStarts()
        val now = java.util.concurrent.atomic.AtomicLong()
        val client = T3Client(scope, routeTimeoutMillis = { 30_000 }, headStartMillis = starts, elapsedMillis = now::get).also { clients += it }
        val routes = listOf(lan.route(RouteKind.Lan, RouteSource.Paired), tunnel.route(RouteKind.Tunnel))
        suspend fun connect(): Set<Boolean> { client.connect(environment(lan.url), routes); assertEquals(RouteKind.Tunnel, client.state.value.activeRoute?.kind); return starts.take() }
        assertEquals(setOf(false), connect())
        assertEquals(setOf(true), connect())
        client.networkChanged()
        assertEquals("Another network, another chance", setOf(false), connect())
        assertEquals(setOf(true), connect())
        gone.set(false)
        assertTrue(client.preflight("env-1", routes.first(), allowInsecureHttp = false, timeoutMillis = 30_000))
        // Later than a connect may still use what the preflight read.
        gone.set(true); now.addAndGet(1_001)
        assertEquals("It answered since", setOf(false), connect())
        assertFalse(lan.tokenSent())
    }

    @Test fun anotherBetterRouteKeepsTheWholeHeadStart() = runBlocking {
        val silent = Host(descriptor = { noAnswer }); val slow = Host(descriptor = { noAnswer }); val tunnel = Host()
        val starts = HeadStarts()
        val client = T3Client(scope, routeTimeoutMillis = { 30_000 }, headStartMillis = starts).also { clients += it }
        client.connect(environment(silent.url), listOf(silent.route(RouteKind.Lan), tunnel.route(RouteKind.Tunnel))); starts.take()
        client.connect(environment(silent.url), listOf(silent.route(RouteKind.Lan), slow.route(RouteKind.Tailnet), tunnel.route(RouteKind.Tunnel)))
        assertEquals(setOf(false), starts.take())
    }

    @Test fun aRouteThatFailsAtOnceIsAskedOnceMoreWhileTheOthersAreSilent() = runBlocking {
        for (failure in listOf(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST), json("oops", 503))) {
            val asked = java.util.concurrent.atomic.AtomicInteger()
            val lan = Host(descriptor = { if (asked.incrementAndGet() == 1) failure else json("""{"environmentId":"env-1","orchestrationProtocolVersion":2}""") })
            val silent = Host(descriptor = { noAnswer })
            val starts = HeadStarts()
            val client = T3Client(scope, routeTimeoutMillis = { 30_000 }, headStartMillis = starts).also { clients += it }
            client.connect(environment(lan.url), listOf(silent.route(RouteKind.Lan), lan.route(RouteKind.Tunnel)))
            assertEquals(RouteKind.Tunnel, client.state.value.activeRoute?.kind)
            assertEquals(2, asked.get())
            assertEquals(listOf(null, null), lan.requests.take(2).map { it.getHeader("Authorization") })
        }
    }

    @Test fun onlyAPassingFailureIsAskedAgainAndNeverTwice() = runBlocking {
        val silent = Host(descriptor = { noAnswer })
        val stranger = Host(environmentId = "someone-else")
        val old = Host(descriptor = { json("""{"environmentId":"env-1","orchestrationProtocolVersion":1}""") })
        val missing = Host(descriptor = { json("", 404) })
        val broken = Host(descriptor = { json("oops", 503) })
        for ((host, asks) in listOf(stranger to 1, old to 1, missing to 1, broken to 2)) {
            try { client(timeout = 2_000).connect(environment(host.url), listOf(silent.route(RouteKind.Lan), host.route(RouteKind.Public))); fail("No route answered") }
            catch (_: PairingException) { }
            assertEquals(asks, host.requests.size)
            assertFalse(host.tokenSent())
        }
        // Alone, it fails at once.
        val alone = Host(descriptor = { json("oops", 503) })
        try { client().connect(environment(alone.url), listOf(alone.route(RouteKind.Lan))); fail("No route answered") } catch (_: PairingException) { }
        assertEquals(1, alone.requests.size)
    }

    @Test fun losingRouteStuckInDnsNeverHoldsUpTheWinnerAndItsTimeoutEndsTheWait() = runBlocking {
        val release = java.util.concurrent.CountDownLatch(1)
        // Cancelling an OkHttp call does not reach a lookup in progress: this one only returns when released.
        val dns = object : Dns {
            override fun lookup(hostname: String): List<java.net.InetAddress> {
                if (hostname == "stuck.test") { release.await(); throw java.net.UnknownHostException(hostname) }
                return Dns.SYSTEM.lookup(hostname)
            }
        }
        val http = OkHttpClient.Builder().dns(dns).build()
        try {
            val tunnel = Host()
            val stuck = EnvironmentRoute(RouteKind.Lan, "https://stuck.test/", RouteSource.Paired)
            val client = T3Client(scope, routeTimeoutMillis = { 10_000 }, http = http).also { clients += it }
            val connecting = async(Dispatchers.Default) { client.connect(environment(stuck.baseUrl), listOf(stuck, tunnel.route(RouteKind.Tunnel))) }
            assertNotNull("The verified route connects without waiting for the stuck lookup", withTimeoutOrNull(3_000) { connecting.await() })
            assertEquals(RouteKind.Tunnel, client.state.value.activeRoute?.kind)

            val alone = T3Client(scope, routeTimeoutMillis = { 300 }, http = http).also { clients += it }
            val failing = async(Dispatchers.Default) { runCatching { alone.connect(environment(stuck.baseUrl), listOf(stuck)) } }
            val outcome = withTimeoutOrNull(3_000) { failing.await() }
            assertNotNull("The route timeout ends a stuck lookup", outcome)
            assertTrue(outcome!!.exceptionOrNull() is PairingException)
            assertTrue(outcome.exceptionOrNull()!!.message.orEmpty().contains("timed out"))
        } finally { release.countDown() }
    }

    @Test fun dpopLosingRoutesSeeOnlyTheCredentialFreeDescriptor() = runBlocking {
        val keyPair = java.security.KeyPairGenerator.getInstance("EC").apply { initialize(java.security.spec.ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val key = JcaDpopKey(keyPair.private, keyPair.public as java.security.interfaces.ECPublicKey)
        val lan = Host(); val tailnet = Host(); val tunnel = Host()
        val client = T3Client(scope, routeTimeoutMillis = { 2_000 }, dpopKey = { key }).also { clients += it }
        val environment = SavedEnvironment("env-1", "Test", lan.url, "fixture-token", tokenType = AccessTokenType.DPoP,
            accessTokenExpiresAtMillis = System.currentTimeMillis() + 3_600_000)
        client.connect(environment, listOf(lan.route(RouteKind.Lan, RouteSource.Paired), tailnet.route(RouteKind.Tailnet), tunnel.route(RouteKind.Tunnel)))
        assertEquals(RouteKind.Lan, client.state.value.activeRoute?.kind)
        assertTrue(lan.requests.any { it.path == "/api/auth/session" && it.getHeader("Authorization") == "DPoP fixture-token" && it.getHeader("DPoP") != null })
        for (loser in listOf(tailnet, tunnel)) {
            assertTrue("Only the descriptor", loser.requests.all { it.path == "/.well-known/t3/environment" })
            assertTrue("No credential or proof", loser.requests.none { it.getHeader("Authorization") != null || it.getHeader("DPoP") != null })
        }
    }

    @Test fun failedSessionReadFallsBackToTheNextVerifiedRoute() = runBlocking {
        val lan = Host(session = json("{}", 503)); val tunnel = Host()
        val client = client()
        client.connect(environment(lan.url), listOf(lan.route(RouteKind.Lan, RouteSource.Paired), tunnel.route(RouteKind.Tunnel)))
        assertEquals(RouteKind.Tunnel, client.state.value.activeRoute?.kind)
        assertEquals(ConnectionStatus.Connected, client.state.value.connection)
        val down = Host(session = json("{}", 503)); val stranger = Host(environmentId = "someone-else")
        try { client.connect(environment(down.url), listOf(stranger.route(RouteKind.Lan), down.route(RouteKind.Tunnel))); fail("No usable route") }
        catch (error: PairingException) {
            assertEquals("A route that answered and then failed outranks another machine's refusal", "Server HTTP error 503", error.message)
            assertEquals(ConnectFailure.Unreachable, error.failure)
        }
        assertFalse(stranger.tokenSent())
    }

    @Test fun identityMismatchSkipsTheRouteWithoutSendingTheToken() = runBlocking {
        val stranger = Host(environmentId = "someone-else"); val tunnel = Host()
        val client = client()
        client.connect(environment(stranger.url), listOf(stranger.route(RouteKind.Lan, RouteSource.Paired), tunnel.route(RouteKind.Tunnel)))
        assertEquals(RouteKind.Tunnel, client.state.value.activeRoute?.kind)
        assertEquals(listOf("/.well-known/t3/environment"), stranger.requests.map { it.path })
        assertFalse("The bearer never reaches a route that answered as another machine", stranger.tokenSent())
    }

    @Test fun aHostRejectionStopsBeforeLaterRoutes() = runBlocking {
        // T3 itself refused the credential (its `credentialFailureReason`, or an unauthenticated session): dead on every route.
        val revoked = json("""{"_tag":"EnvironmentAuthInvalidError","code":"auth_invalid","reason":"invalid_credential","credentialFailureReason":"session_revoked"}""", 401)
        for (session in listOf(revoked, json("""{"authenticated":false}"""))) {
            val lan = Host(session = session); val tunnel = Host()
            val client = client()
            try { client.connect(environment(lan.url), listOf(lan.route(RouteKind.Lan, RouteSource.Paired), tunnel.route(RouteKind.Tunnel))); fail("A rejected token must stop") }
            catch (error: PairingException) { assertEquals(ConnectFailure.AuthRejected, error.failure) }
            assertFalse("The token is dead on every route of the host", tunnel.tokenSent())
            assertEquals(ConnectionStatus.Error, client.state.value.connection)
            assertNull(client.state.value.activeRoute)
        }
    }

    @Test fun aBareRefusalOnOneRouteFallsBackToTheNextRoute() = runBlocking {
        // A proxy guarding /api/* on one route (Cloudflare Access, a WAF) says nothing about the saved sign-in.
        for (refusal in listOf(json("""{"error":"unauthorized"}""", 401), json("{}", 403))) {
            val lan = Host(session = refusal); val tunnel = Host()
            val client = client()
            client.connect(environment(lan.url), listOf(lan.route(RouteKind.Lan, RouteSource.Paired), tunnel.route(RouteKind.Tunnel)))
            assertEquals(RouteKind.Tunnel, client.state.value.activeRoute?.kind)
            assertEquals(ConnectionStatus.Connected, client.state.value.connection)
        }
        // Refused on its only route: reported, but not as a rejected sign-in.
        val guarded = Host(session = json("""{"error":"unauthorized"}""", 401))
        try { client().connect(environment(guarded.url), listOf(guarded.route(RouteKind.Lan))); fail("Refused") }
        catch (error: PairingException) { assertEquals(ConnectFailure.Denied, error.failure); assertEquals("Authorization expired or denied; pair again", error.message) }
    }

    @Test fun aSilentRouteNeverHidesARefusalAndATunnelRefusalNeverOutranksTheDirectRoutes() = runBlocking {
        val stranger = Host(environmentId = "someone-else")
        val silent = Host(descriptor = { MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE) })
        val client = client(timeout = 300)
        // T3 #43674: a route that never answered cannot explain why an answering host refused, wherever it ranks.
        for (routes in listOf(listOf(stranger.route(RouteKind.Lan), silent.route(RouteKind.Public)), listOf(silent.route(RouteKind.Lan), stranger.route(RouteKind.Public)))) {
            try { client.connect(environment(stranger.url), routes); fail("No route answered") }
            catch (error: PairingException) { assertEquals("Environment identity changed; pair again", error.message); assertEquals(ConnectFailure.Identity, error.failure) }
        }
        // T3 #44365: a tunnel refusal says nothing about the direct routes, so a silent direct route keeps it retryable.
        try { client.connect(environment(silent.url), listOf(silent.route(RouteKind.Lan), stranger.route(RouteKind.Tunnel))); fail("No route answered") }
        catch (error: PairingException) {
            assertEquals("T3 connection timed out. Check the server and network, then try again.", error.message)
            assertEquals(ConnectFailure.Unreachable, error.failure)
        }
        // Only refusals left: the tunnel's is still reported.
        try { client.connect(environment(stranger.url), listOf(stranger.route(RouteKind.Tunnel))); fail("Another machine") }
        catch (error: PairingException) { assertEquals(ConnectFailure.Identity, error.failure) }
        assertFalse(stranger.tokenSent() || silent.tokenSent())
        assertEquals(ConnectionStatus.Error, client.state.value.connection)
    }

    @Test fun urlPolicyStillGuardsEveryRoute() = runBlocking {
        val tunnel = Host()
        val client = client()
        val blocked = listOf(EnvironmentRoute(RouteKind.Lan, "http://192.168.1.20:3773/", RouteSource.Learned), EnvironmentRoute(RouteKind.Public, "http://8.8.8.8/", RouteSource.Learned))
        client.connect(environment(tunnel.url), blocked + tunnel.route(RouteKind.Tunnel))
        assertEquals(RouteKind.Tunnel, client.state.value.activeRoute?.kind)
        try { client.connect(environment(tunnel.url), blocked); fail("Blocked routes are never contacted") }
        catch (error: PairingException) { assertTrue(error.message.orEmpty().startsWith("Use HTTPS or SSH")) }
    }

    @Test fun aRejectedSessionSaysWhyTheCredentialFailed() = runBlocking {
        val client = client(timeout = 300)
        suspend fun message(session: MockResponse, kind: ConnectFailure = ConnectFailure.AuthRejected): String? {
            val host = Host(session = session)
            return try { client.connect(environment(host.url), listOf(host.route(RouteKind.Lan))); fail("The connect must fail"); null }
            catch (error: PairingException) { assertEquals(kind, error.failure); error.message }
        }
        fun rejected(reason: String) = json("""{"_tag":"EnvironmentAuthInvalidError","code":"auth_invalid","reason":"invalid_credential","credentialFailureReason":"$reason"}""", 401)
        assertEquals("Session expired; pair again.", message(rejected("session_expired")))
        assertEquals("This device was revoked; pair again.", message(rejected("session_revoked")))
        // Unknown reasons keep the generic text; a 401 without T3's reason is a refusal, not a rejected sign-in.
        assertEquals("Authorization expired or denied; pair again", message(rejected("something_new")))
        assertEquals("Authorization expired or denied; pair again", message(json("""{"error":"unauthorized"}""", 401), ConnectFailure.Denied))
    }

    @Test fun notAuthenticatedSessionSaysPairAgain() = runBlocking {
        // An expired, non-renewable pairing: the session check answers 200 with `authenticated: false`.
        val host = Host(session = json("""{"authenticated":false}"""))
        val client = client(timeout = 300)
        val error = try { client.connect(environment(host.url), listOf(host.route(RouteKind.Lan))); fail("The connect must fail"); error("unreachable") }
            catch (error: PairingException) { error }
        assertEquals(ConnectFailure.AuthRejected, error.failure)
        val message = error.message.orEmpty()
        assertTrue(message, message.contains("pair again", ignoreCase = true))
        assertFalse(message, message.contains("Check the network"))
        assertEquals(message, client.state.value.error)
    }

    @Test fun aFailedConnectSaysWhetherTheMachineWasOnlyUnreachable() = runBlocking {
        val client = client(timeout = 300)
        suspend fun failure(environment: SavedEnvironment, routes: List<EnvironmentRoute>): ConnectFailure =
            try { client.connect(environment, routes); fail("The connect must fail"); error("unreachable") } catch (error: PairingException) { error.failure }
        // Silent, refused and server errors before the session check are reachability failures.
        val silent = Host(descriptor = { MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE) })
        assertEquals(ConnectFailure.Unreachable, failure(environment(silent.url), listOf(silent.route(RouteKind.Lan))))
        val broken = Host(descriptor = { json("oops", 502) })
        val closed = Host().also { it.server.shutdown() }
        assertEquals(ConnectFailure.Unreachable, failure(environment(broken.url), listOf(broken.route(RouteKind.Lan), closed.route(RouteKind.Tunnel))))
        val failingSession = Host(session = json("oops", 500))
        assertEquals(ConnectFailure.Unreachable, failure(environment(failingSession.url), listOf(failingSession.route(RouteKind.Lan))))
        // The descriptor answers in time but the session check is refused: actionable, never "offline".
        val refused = Host(session = json("""{"error":"unauthorized"}""", 401))
        assertEquals(ConnectFailure.Denied, failure(environment(refused.url), listOf(refused.route(RouteKind.Lan))))
        val rejected = Host(session = json("""{"reason":"invalid_credential","credentialFailureReason":"session_expired"}""", 401))
        assertEquals(ConnectFailure.AuthRejected, failure(environment(rejected.url), listOf(rejected.route(RouteKind.Lan))))
        val signedOut = Host(session = json("""{"authenticated":false}"""))
        assertEquals(ConnectFailure.AuthRejected, failure(environment(signedOut.url), listOf(signedOut.route(RouteKind.Lan))))
        // A refused address or another machine needs the user, even when another route was merely silent.
        val blocked = EnvironmentRoute(RouteKind.Public, "http://8.8.8.8/", RouteSource.Learned)
        assertEquals(ConnectFailure.UrlPolicy, failure(environment(silent.url), listOf(blocked, silent.route(RouteKind.Tunnel))))
        val stranger = Host(environmentId = "someone-else")
        assertEquals(ConnectFailure.Identity, failure(environment(silent.url), listOf(stranger.route(RouteKind.Lan), silent.route(RouteKind.Tunnel))))
        // A tunnel refusal stays a reachability failure while a direct route was only silent.
        assertEquals(ConnectFailure.Unreachable, failure(environment(silent.url), listOf(silent.route(RouteKind.Lan), stranger.route(RouteKind.Tunnel))))
        // The session check passed and a later step failed.
        val noSocket = Host().also { host ->
            val base = host.server.dispatcher
            host.server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    if (request.path.orEmpty().startsWith("/ws?")) json("oops", 500) else base.dispatch(request)
            }
        }
        assertEquals(ConnectFailure.AfterSession, failure(environment(noSocket.url), listOf(noSocket.route(RouteKind.Lan))))
    }

    @Test fun singleRouteConnectKeepsClassifiedPairedRoute() = runBlocking {
        val host = Host()
        val client = client()
        client.connect(environment(host.url))
        assertEquals(EnvironmentRoute(RouteKind.Lan, host.url, RouteSource.Paired), client.state.value.activeRoute)
        val stranger = Host(environmentId = "someone-else")
        try { client.connect(environment(stranger.url)); fail("Identity mismatch") } catch (_: PairingException) { }
        assertFalse(stranger.tokenSent())
    }

    @Test fun linkStateMapsToTunnelHints() {
        fun hint(body: String) = tunnelHint(Json.parseToJsonElement(body).jsonObject)
        assertEquals(TunnelHint.Active("prod-fixture.t3coderelay.com"), hint("""{"linked":true,"managedTunnelActive":true,"tunnelHostname":"prod-fixture.t3coderelay.com","relayUrl":null,"future":1}"""))
        assertEquals("managedTunnelActive may be absent", TunnelHint.Active("prod-fixture.t3coderelay.com"), hint("""{"linked":true,"tunnelHostname":"prod-fixture.t3coderelay.com"}"""))
        assertEquals("Older servers omit tunnelHostname", TunnelHint.Unknown, hint("""{"linked":true,"managedTunnelActive":true}"""))
        assertEquals(TunnelHint.Unknown, hint("""{"linked":true,"managedTunnelActive":false,"tunnelHostname":"prod-fixture.t3coderelay.com"}"""))
        assertEquals(TunnelHint.Unknown, hint("""{"linked":true,"tunnelHostname":"  "}"""))
        assertEquals(TunnelHint.NotLinked, hint("""{"linked":false,"tunnelHostname":"prod-fixture.t3coderelay.com"}"""))
        assertEquals(TunnelHint.NotLinked, hint("""{"linked":true,"linkRevoked":true,"tunnelHostname":"prod-fixture.t3coderelay.com"}"""))
        assertEquals(TunnelHint.Unknown, hint("""{}"""))
        assertEquals(TunnelHint.Unknown, hint("""{"linked":"true","tunnelHostname":"prod-fixture.t3coderelay.com"}"""))
    }

    @Test fun directEndpointsAreParsedTolerantly() {
        fun parse(body: String) = directEndpointHints(Json.parseToJsonElement(body).jsonObject)
        assertNull(parse("""{"providers":[]}"""))
        assertEquals(emptyList<DirectEndpointHint>(), parse("""{"directEndpoints":[]}"""))
        assertEquals(listOf(DirectEndpointHint("lan", "http://192.168.1.20:3773"), DirectEndpointHint("vpn", "https://box.example.test")),
            parse("""{"directEndpoints":[{"kind":"lan","httpBaseUrl":"http://192.168.1.20:3773","extra":true},{"kind":"lan"},{"httpBaseUrl":"https://x.test"},7,{"kind":"vpn","httpBaseUrl":"https://box.example.test"}]}"""))
    }

    @Test fun connectEmitsOneHintWithDirectEndpointsAndLinkState() = runBlocking {
        val host = Host(config = """{"providers":[],"directEndpoints":[{"kind":"lan","httpBaseUrl":"http://192.168.1.20:3773"}]}""",
            linkState = { json("""{"linked":true,"managedTunnelActive":true,"tunnelHostname":"prod-fixture.t3coderelay.com","publishAgentActivity":false}""") })
        val client = client()
        val hints = scope.async { withTimeout(30_000) { client.routeHints.first() } }
        yield(); delay(50)
        client.connect(environment(host.url))
        // The first config snapshot's endpoints may predate T3's network discovery: they only add routes.
        assertEquals(RouteHints("env-1", listOf(DirectEndpointHint("lan", "http://192.168.1.20:3773")), TunnelHint.Active("prod-fixture.t3coderelay.com"), additive = true), hints.await())
        val linkState = host.requests.single { it.path == "/api/connect/link-state" }
        assertEquals("Bearer fixture-token", linkState.getHeader("Authorization"))
    }

    @Test fun missingLinkStateAndEndpointsGiveUnknownHintsWithoutFailing() = runBlocking {
        val host = Host(linkState = { json("""{"error":"not found"}""", 404) })
        val client = client()
        val hints = scope.async { withTimeout(30_000) { client.routeHints.first() } }
        yield(); delay(50)
        client.connect(environment(host.url))
        assertEquals(RouteHints("env-1", null, TunnelHint.Unknown, additive = true), hints.await())
        assertEquals(ConnectionStatus.Connected, client.state.value.connection)
        val silent = Host(linkState = { MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE) })
        val late = scope.async { withTimeout(8_000) { client.routeHints.first() } }
        yield(); delay(50)
        client.connect(environment(silent.url))
        assertEquals("A silent link-state times out as Unknown", RouteHints("env-1", null, TunnelHint.Unknown, additive = true), late.await())
        assertEquals(ConnectionStatus.Connected, client.state.value.connection)
    }

    @Test fun configSnapshotsEmitOnlyChangedDirectEndpointsAndNeverDisturbTheSession() = runBlocking {
        val first = """[{"kind":"lan","httpBaseUrl":"http://192.168.1.20:3773"}]"""
        val host = Host(config = """{"providers":[],"directEndpoints":$first}""")
        val client = client()
        val received = Channel<RouteHints>(Channel.UNLIMITED)
        val collector = scope.launch { client.routeHints.collect { received.send(it) } }
        yield(); delay(50)
        client.connect(environment(host.url))
        assertTrue("The first snapshot's list is provisional", withTimeout(30_000) { received.receive() }.also { assertEquals(TunnelHint.Unknown, it.tunnel) }.additive)
        withTimeout(30_000) { client.state.first { it.canWrite } }
        val socket = host.socket.await(); val stream = host.configStream.await()
        fun chunk(vararg values: String) = socket.send("""{"_tag":"Chunk","requestId":"$stream","values":[${values.joinToString(",")}]}""")
        chunk("""{"version":1,"type":"snapshot","config":{"providers":[],"directEndpoints":$first}}""")
        chunk("""{"version":1,"type":"providerStatuses","payload":{"providers":[]}}""", """{"version":2,"type":"future.event","payload":{}}""")
        chunk("""{"version":1,"type":"snapshot","config":{"providers":[]}}""")
        chunk("""{"version":1,"type":"snapshot","config":{"providers":[],"directEndpoints":[{"kind":"tailnet","httpBaseUrl":"https://box.tail.ts.net"}]}}""")
        val changed = withTimeout(30_000) { received.receive() }
        assertEquals("A later snapshot's list is complete", RouteHints("env-1", listOf(DirectEndpointHint("tailnet", "https://box.tail.ts.net")), TunnelHint.Unknown), changed)
        delay(100)
        assertTrue("Unchanged, absent and unknown events emit nothing", received.tryReceive().isFailure)
        // An older server rejecting or ending the optional config stream leaves the session alone.
        socket.send("""{"_tag":"Exit","requestId":"$stream","exit":{"_tag":"Failure","cause":[{"_tag":"Fail","error":{"_tag":"Unknown"}}]}}""")
        delay(200)
        assertEquals(ConnectionStatus.Connected, client.state.value.connection)
        assertTrue(client.state.value.canWrite)
        collector.cancel()
    }

    @Test fun theFirstSnapshotsEndpointsSettleWhenNoLaterSnapshotChangesThem() = runBlocking {
        val lan = listOf(DirectEndpointHint("lan", "http://192.168.1.20:3773"))
        val host = Host(config = """{"providers":[],"directEndpoints":[{"kind":"lan","httpBaseUrl":"http://192.168.1.20:3773"}]}""")
        val client = client(settle = 300)
        val received = Channel<RouteHints>(Channel.UNLIMITED)
        val collector = scope.launch { client.routeHints.collect { received.send(it) } }
        yield(); delay(50)
        client.connect(environment(host.url))
        assertEquals(RouteHints("env-1", lan, TunnelHint.Unknown, additive = true), withTimeout(30_000) { received.receive() })
        assertEquals("T3 found nothing more, so the list may now remove routes", RouteHints("env-1", lan, TunnelHint.Unknown), withTimeout(30_000) { received.receive() })
        delay(500)
        assertTrue("It settles once", received.tryReceive().isFailure)
        collector.cancel()
    }

    @Test fun aDisconnectBeforeTheEndpointsSettleNeverLetsThemRemoveRoutes() = runBlocking {
        val host = Host(config = """{"providers":[],"directEndpoints":[]}""")
        val client = client(settle = 300)
        val received = Channel<RouteHints>(Channel.UNLIMITED)
        val collector = scope.launch { client.routeHints.collect { received.send(it) } }
        yield(); delay(50)
        client.connect(environment(host.url))
        assertTrue(withTimeout(30_000) { received.receive() }.additive)
        client.disconnect()
        delay(600)
        assertTrue("No complete list from a connection that ended", received.tryReceive().isFailure)
        collector.cancel()
    }

    @Test fun snapshotBeforeLinkStateFoldsIntoTheFirstCombinedHint() = runBlocking {
        val host = Host(config = """{"providers":[],"directEndpoints":[{"kind":"lan","httpBaseUrl":"http://192.168.1.20:3773"}]}""",
            linkState = { MockResponse().setBodyDelay(1, TimeUnit.SECONDS).setBody("""{"linked":true,"tunnelHostname":"prod-fixture.t3coderelay.com"}""") })
        val client = client()
        val received = Channel<RouteHints>(Channel.UNLIMITED)
        val collector = scope.launch { client.routeHints.collect { received.send(it) } }
        yield(); delay(50)
        client.connect(environment(host.url))
        val socket = host.socket.await(); val stream = host.configStream.await()
        socket.send("""{"_tag":"Chunk","requestId":"$stream","values":[{"version":1,"type":"snapshot","config":{"providers":[],"directEndpoints":[{"kind":"tailnet","httpBaseUrl":"https://box.tail.ts.net"}]}}]}""")
        val first = withTimeout(30_000) { received.receive() }
        assertEquals(RouteHints("env-1", listOf(DirectEndpointHint("tailnet", "https://box.tail.ts.net")), TunnelHint.Active("prod-fixture.t3coderelay.com")), first)
        delay(100)
        assertTrue("The early snapshot is not emitted separately", received.tryReceive().isFailure)
        collector.cancel()
    }

    @Test fun hintsStopWithTheConnection() = runBlocking {
        val host = Host(linkState = { MockResponse().setBodyDelay(1, TimeUnit.SECONDS).setBody("""{"linked":true,"tunnelHostname":"prod-fixture.t3coderelay.com"}""") })
        val client = client()
        val received = Channel<RouteHints>(Channel.UNLIMITED)
        val collector = scope.launch { client.routeHints.collect { received.send(it) } }
        yield(); delay(50)
        client.connect(environment(host.url))
        client.disconnect()
        delay(1_500)
        assertTrue("A link-state reply after disconnect is dropped", received.tryReceive().isFailure)
        collector.cancel()
    }

    @Test fun preflightIsCredentialFreeBoundedAndLeavesTheConnectionAlone() = runBlocking {
        val host = Host(); val stranger = Host(environmentId = "someone-else")
        val silent = Host(descriptor = { MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE) })
        val client = client()
        client.connect(environment(host.url))
        val before = withTimeout(30_000) { client.state.first { it.canWrite } }
        assertTrue(client.preflight("env-1", host.route(RouteKind.Tunnel), false, 2_000))
        assertFalse(client.preflight("env-1", stranger.route(RouteKind.Lan), false, 2_000))
        val started = System.nanoTime()
        assertFalse(client.preflight("env-1", silent.route(RouteKind.Lan), false, 300))
        assertTrue("A silent route is abandoned at its timeout", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 2_000)
        assertFalse(client.preflight("env-1", EnvironmentRoute(RouteKind.Lan, "http://192.168.1.20:3773/", RouteSource.Learned), false, 300))
        assertFalse(client.preflight("env-1", EnvironmentRoute(RouteKind.Ssh, "", RouteSource.Paired), true, 300))
        assertFalse(client.preflight("env-1", EnvironmentRoute(RouteKind.Lan, refusedUrl(), RouteSource.Learned), false, 2_000))
        assertFalse(host.requests.filter { it.path == "/.well-known/t3/environment" }.drop(1).any { it.getHeader("Authorization") != null })
        assertFalse(stranger.tokenSent() || silent.tokenSent())
        assertEquals(before, client.state.value)
    }

    @Test fun idleForRouteSwitchOnlyWithoutMutationInFlight() = runBlocking {
        val host = Host(); host.answerDispatch = false
        val client = client()
        assertTrue(client.isIdleForRouteSwitch())
        client.connect(environment(host.url))
        withTimeout(30_000) { client.state.first { it.canWrite } }
        client.selectThread("t")
        withTimeout(30_000) { client.state.first { it.canWrite && it.selectedThreadId == "t" } }
        assertTrue(client.isIdleForRouteSwitch())
        val socket = host.socket.await()
        val send = scope.async { runCatching { client.sendMessage("fixture") } }
        val id = withTimeout(30_000) { host.dispatched.receive() }
        assertFalse("A pending mutation blocks a route switch", client.isIdleForRouteSwitch())
        socket.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Success","value":{"sequence":1}}}""")
        assertTrue(withTimeout(30_000) { send.await() }.isSuccess)
        assertTrue(client.isIdleForRouteSwitch())
    }

    @Test fun reconnectWalksTheLastRoutePlan() = runBlocking {
        val lan = Host(); val tunnel = Host()
        val client = client()
        val routes = listOf(lan.route(RouteKind.Lan, RouteSource.Paired), tunnel.route(RouteKind.Tunnel))
        client.connect(environment(lan.url), routes)
        lan.server.shutdown()
        client.reconnect()
        assertEquals(RouteKind.Tunnel, client.state.value.activeRoute?.kind)
    }

    /** Connects to [host] over a single [kind] route with the thread `t` selected and writable. */
    private suspend fun connected(host: Host, kind: RouteKind, client: T3Client = client()): T3Client {
        client.connect(environment(host.url), listOf(host.route(kind)))
        client.selectThread("t")
        withTimeout(30_000) { client.state.first { it.canWrite && it.selectedThreadId == "t" } }
        return client
    }

    @Test fun aStalledSocketIsReplacedWithinSecondsAndItsMutationIsUncertainNotReplayed() = runBlocking {
        for ((kind, atLeast) in listOf(RouteKind.Lan to SILENT_SOCKET_CHECK_AFTER_MS, RouteKind.Tunnel to REMOTE_SILENT_SOCKET_BASE_MS)) {
            val host = Host()
            val client = connected(host, kind)
            host.stalled = true
            val started = System.nanoTime()
            val send = runCatching { client.sendMessage("fixture") }
            val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            assertTrue("$kind: ${send.exceptionOrNull()}", send.exceptionOrNull() is UncertainOutcomeException)
            // The fixture host answers at once, so the tunnel's socket is given up before the limit of a slow link.
            val atMost = if (kind == RouteKind.Tunnel) REMOTE_SILENT_SOCKET_AFTER_MS else atLeast + 3_000
            assertTrue("$kind replaced after $elapsed ms", elapsed >= UNANSWERED_REQUEST_MS + atLeast && elapsed < UNANSWERED_REQUEST_MS + atMost)
            assertEquals(ConnectionStatus.Error, client.state.value.connection)
            assertFalse(client.state.value.canWrite)
            assertTrue(client.state.value.error.orEmpty().contains("uncertain"))
            assertTrue("The socket was probed", host.pings.get() >= 1)
            assertTrue("The host was asked over HTTP", host.requests.count { it.path == "/.well-known/t3/environment" } >= 2)
            withTimeout(1_000) { host.dispatched.receive() }
            host.stalled = false
            client.reconnect()
            withTimeout(30_000) { client.state.first { it.connection == ConnectionStatus.Connected } }
            delay(300)
            assertNull("A mutation is never replayed after the socket swap", host.dispatched.tryReceive().getOrNull())
        }
    }

    private fun Host.descriptorReads() = requests.count { it.path == "/.well-known/t3/environment" }

    /** Each check has a limit far beyond the test's own, so ending at all means the host's answer ended it. */
    @Test fun afterANetworkChangeASilentSocketFailsOnceItsHostAnswers() = runBlocking {
        val failures = java.util.concurrent.atomic.AtomicInteger()
        val host = Host(descriptor = { if (failures.getAndDecrement() > 0) json("oops", 503) else json("""{"environmentId":"env-1","orchestrationProtocolVersion":2}""") })
        val client = connected(host, RouteKind.Lan)
        host.stalled = true; failures.set(2)
        val before = host.descriptorReads()
        assertFalse(client.verifyLinkAfterNetworkChange(600_000))
        assertEquals(ConnectionStatus.Error, client.state.value.connection); assertFalse(client.state.value.canWrite)
        val checks = host.requests.filter { it.path == "/.well-known/t3/environment" }.drop(before)
        assertEquals("Asked until it answered", 3, checks.size)
        assertTrue("No credential", checks.all { it.getHeader("Authorization") == null && it.getHeader("DPoP") == null })
    }

    @Test fun afterANetworkChangeAnySocketFrameKeepsTheConnection() = runBlocking {
        val gone = java.util.concurrent.atomic.AtomicBoolean()
        val host = Host(descriptor = { if (gone.get()) noAnswer else json("""{"environmentId":"env-1","orchestrationProtocolVersion":2}""") })
        val client = connected(host, RouteKind.Lan)
        gone.set(true)
        assertTrue(client.verifyLinkAfterNetworkChange(600_000))
        assertEquals(ConnectionStatus.Connected, client.state.value.connection); assertTrue(client.state.value.canWrite)
    }

    @Test fun afterANetworkChangeAnIdleSocketMayAnswerShortlyAfterItsHost() = runBlocking {
        assertEquals(150L, networkChangeGraceMillis(idle = true))
        assertEquals(1_000L, networkChangeGraceMillis(idle = false))
        // The grace is read once the host answered, and the pong comes only after that.
        for (grace in listOf(600_000L, 0L)) {
            val hostAnswered = CompletableDeferred<Boolean>()
            val host = Host()
            val client = connected(host, RouteKind.Lan, T3Client(scope, networkChangeGraceMillis = { idle -> hostAnswered.complete(idle); grace }).also { clients += it })
            host.answerPings = false
            val check = async { client.verifyLinkAfterNetworkChange(600_000) }
            assertTrue("Idle", hostAnswered.await())
            if (grace > 0) host.socket.await().send("""{"_tag":"Pong"}""")
            assertEquals(grace > 0, check.await())
            assertEquals(if (grace > 0) ConnectionStatus.Connected else ConnectionStatus.Error, client.state.value.connection)
            assertEquals(grace > 0, client.state.value.canWrite)
        }
    }

    @Test fun afterANetworkChangeTheHostMayAnswerOnAnotherRoute() = runBlocking {
        val gone = java.util.concurrent.atomic.AtomicBoolean()
        val lan = Host(descriptor = { if (gone.get()) noAnswer else json("""{"environmentId":"env-1","orchestrationProtocolVersion":2}""") })
        val tunnel = Host()
        val client = connected(lan, RouteKind.Lan)
        lan.stalled = true; gone.set(true)
        assertFalse(client.verifyLinkAfterNetworkChange(600_000, listOf(lan.route(RouteKind.Lan), tunnel.route(RouteKind.Tunnel))))
        assertEquals(ConnectionStatus.Error, client.state.value.connection)
        assertEquals(1, tunnel.requests.size); assertFalse(tunnel.tokenSent())
    }

    @Test fun afterANetworkChangeAnotherMachineOrABlockedAddressProvesNothing() = runBlocking {
        val gone = java.util.concurrent.atomic.AtomicBoolean()
        val host = Host(descriptor = { if (gone.get()) noAnswer else json("""{"environmentId":"env-1","orchestrationProtocolVersion":2}""") })
        val stranger = Host(environmentId = "someone-else")
        val client = connected(host, RouteKind.Lan)
        host.answerPings = false; gone.set(true)
        val blocked = EnvironmentRoute(RouteKind.Public, "http://8.8.8.8/", RouteSource.Learned)
        val check = async { client.verifyLinkAfterNetworkChange(600_000, listOf(stranger.route(RouteKind.Lan), blocked)) }
        // Two full answers from the other machine, then the socket speaks up after all.
        withTimeout(60_000) { while (stranger.descriptorReads() < 2) delay(10) }
        delay(2 * NETWORK_CHANGE_SOCKET_GRACE_MS)
        assertTrue(check.isActive)
        host.socket.await().send("""{"_tag":"Pong"}""")
        assertTrue(check.await())
        assertFalse(stranger.tokenSent())
    }

    @Test fun afterANetworkChangeAHostSilentEverywhereEndsAtTheLimit() = runBlocking {
        val gone = java.util.concurrent.atomic.AtomicBoolean()
        val host = Host(descriptor = { if (gone.get()) noAnswer else json("""{"environmentId":"env-1","orchestrationProtocolVersion":2}""") })
        val client = connected(host, RouteKind.Lan)
        host.stalled = true; gone.set(true)
        assertFalse(client.verifyLinkAfterNetworkChange(400))
        assertEquals(ConnectionStatus.Error, client.state.value.connection)
    }

    @Test fun afterANetworkChangeACommandInFlightHoldsTheSocketLongerAndIsNeverReplayed() = runBlocking {
        val host = Host()
        val client = connected(host, RouteKind.Lan)
        host.stalled = true
        val sending = async { runCatching { client.sendMessage("hello") } }
        withTimeout(30_000) { host.dispatched.receive() }
        val started = System.nanoTime()
        assertFalse(client.verifyLinkAfterNetworkChange(600_000))
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) >= NETWORK_CHANGE_BUSY_GRACE_MS)
        assertTrue("The outcome is uncertain", sending.await().isFailure)
        host.stalled = false
        client.reconnect()
        withTimeout(30_000) { client.state.first { it.canWrite } }
        delay(300)
        assertTrue("Sent exactly once", host.dispatched.tryReceive().isFailure)
    }

    @Test fun theRemoteSilentSocketLimitFollowsTheRoundTrip() {
        assertEquals(1_000L, remoteSilentSocketAfterMillis(0))
        assertEquals(1_250L, remoteSilentSocketAfterMillis(50))
        assertEquals(2_500L, remoteSilentSocketAfterMillis(300))
        assertEquals("A slow link keeps the old limit", REMOTE_SILENT_SOCKET_AFTER_MS, remoteSilentSocketAfterMillis(4_000))
    }

    @Test fun aStalledSocketWhoseHostIsSilentToo() = runBlocking {
        val httpDown = java.util.concurrent.atomic.AtomicBoolean()
        val host = Host(descriptor = { if (httpDown.get()) MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE) else json("""{"environmentId":"env-1","orchestrationProtocolVersion":2}""") })
        val client = connected(host, RouteKind.Lan, client(probeTimeout = 800))
        host.stalled = true; httpDown.set(true)
        assertTrue(runCatching { client.sendMessage("fixture") }.exceptionOrNull() is UncertainOutcomeException)
        assertEquals("Nothing answered within the probe timeout", ConnectionStatus.Error, client.state.value.connection)
    }

    @Test fun aSlowReplyOnALiveSocketKeepsTheConnection() = runBlocking {
        val host = Host(); host.answerDispatch = false
        val client = connected(host, RouteKind.Tunnel)
        val socket = host.socket.await()
        val send = scope.async { runCatching { client.sendMessage("fixture") } }
        val id = withTimeout(30_000) { host.dispatched.receive() }
        delay(UNANSWERED_REQUEST_MS + REMOTE_SILENT_SOCKET_AFTER_MS + 500)
        assertTrue("The unanswered request probed the socket", host.pings.get() >= 1)
        assertEquals("The pong proves the socket alive", ConnectionStatus.Connected, client.state.value.connection)
        socket.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Success","value":{"sequence":1}}}""")
        assertTrue(withTimeout(30_000) { send.await() }.isSuccess)
    }

    /** T3 `splitSocketFrame` by characters (the fixtures are ASCII): every part but the last starts with U+001E. */
    private fun parts(frame: String, size: Int): List<String> {
        val chunks = frame.chunked(size)
        return chunks.dropLast(1).map { "\u001e$it" } + chunks.last()
    }

    @Test fun aLargeReplyArrivingInPartsSurvivesTheStallProbeWhereTheSameWholeFrameFails() = runBlocking {
        val spread = UNANSWERED_REQUEST_MS + SILENT_SOCKET_CHECK_AFTER_MS + 800 + 1_200
        val partCount = 12
        for (parted in listOf(true, false)) {
            val host = Host(); host.answerDispatch = false
            val client = connected(host, RouteKind.Lan, client(probeTimeout = 800))
            assertEquals("1", host.upgrade.queryParameter("frameParts"))
            val socket = host.socket.await()
            val send = scope.async { runCatching { client.sendMessage("fixture") } }
            val id = withTimeout(30_000) { host.dispatched.receive() }
            // While one frame streams in, the host's pong queues behind it.
            host.answerPings = false
            val reply = """{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Success","value":{"sequence":1,"pad":"${"p".repeat(6_000)}"}}}"""
            val started = System.nanoTime()
            if (parted) parts(reply, reply.length / partCount + 1).forEach { delay(spread / partCount); socket.send(it) }
            else { delay(spread); socket.send(reply) }
            val outcome = withTimeout(30_000) { send.await() }
            if (parted) {
                assertTrue("Delivered over ${TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)} ms: ${outcome.exceptionOrNull()}", outcome.isSuccess)
                assertEquals(ConnectionStatus.Connected, client.state.value.connection)
                assertEquals("No part made the client probe the socket", 0, host.pings.get())
            } else {
                assertTrue("${outcome.exceptionOrNull()}", outcome.exceptionOrNull() is UncertainOutcomeException)
                assertEquals("A silent socket is still replaced", ConnectionStatus.Error, client.state.value.connection)
            }
        }
    }

    @Test fun aPartialFrameDiesWithItsSocket() = runBlocking {
        val host = Host()
        val client = connected(host, RouteKind.Lan)
        val stream = host.configStream.await()
        host.socket.await().send("\u001e{\"_tag\":\"Chunk\",\"requestId\":\"$stream\",\"values\":[")
        client.reconnect()
        // The next socket's frames decode on their own; a held part prefixed to them would fail the connection.
        withTimeout(30_000) { client.state.first { it.connection == ConnectionStatus.Connected && it.canWrite } }
        delay(200)
        assertEquals(ConnectionStatus.Connected, client.state.value.connection)
    }

    @Test fun anAckWindowIsAskedForOnlyWhereAdvertisedAndBatchesStreamAcks() = runBlocking {
        for (advertised in listOf(true, false)) {
            val capabilities = if (advertised) ""","capabilities":{"wsAckWindow":4}""" else ""
            val host = Host(descriptor = { json("""{"environmentId":"env-1","orchestrationProtocolVersion":2$capabilities}""") })
            connected(host, RouteKind.Lan)
            assertEquals(if (advertised) "4" else null, host.upgrade.queryParameter("ackWindow"))
            val socket = host.socket.await()
            val stream = host.configStream.await()
            // The config snapshot was the stream's first Chunk; seven more make eight.
            repeat(7) { socket.send("""{"_tag":"Chunk","requestId":"$stream","values":[]}""") }
            val expected = if (advertised) 2 else 8
            withTimeout(30_000) { while (host.acks.count { it == stream } < expected) delay(10) }
            delay(200)
            assertEquals(expected, host.acks.count { it == stream })
        }
    }

    @Test fun anIdleSocketIsNeverProbed() = runBlocking {
        val host = Host()
        val client = connected(host, RouteKind.Lan)
        delay(UNANSWERED_REQUEST_MS * 3)
        assertEquals("No request awaits a reply, so nothing pings before the heartbeat", 0, host.pings.get())
        assertEquals(ConnectionStatus.Connected, client.state.value.connection)
    }

    @Test fun theHeartbeatDropsASocketOnlyAfterAWholeIntervalWithoutAnyFrame() = runBlocking {
        val interval = 1_000L
        val host = Host()
        val client = connected(host, RouteKind.Lan, client(heartbeat = interval))
        val socket = host.socket.await()
        val stream = host.configStream.await()
        // Ping 1 is answered; every later one is not.
        assertEquals(1, withTimeout(30_000) { host.pingsSeen.receive() })
        host.answerPings = false
        assertEquals(2, withTimeout(30_000) { host.pingsSeen.receive() })
        // Any frame after ping 2 counts, though no pong came: tick 3 keeps the socket and sends ping 3.
        socket.send("""{"_tag":"Chunk","requestId":"$stream","values":[]}""")
        assertEquals(3, withTimeout(30_000) { host.pingsSeen.receive() })
        val pinged = System.nanoTime()
        assertEquals("A frame after the ping kept the socket", ConnectionStatus.Connected, client.state.value.connection)
        // Nothing follows ping 3: the next tick drops the socket.
        withTimeout(interval * 3) { client.state.first { it.connection == ConnectionStatus.Error } }
        val after = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - pinged)
        assertTrue("Dropped $after ms after the unanswered ping", after >= interval / 2)
        assertTrue(client.state.value.error.orEmpty().contains("timed out"))
    }

    @Test fun aHostCheckStalledInItsBodyIsCancelledWhenTheSocketAnswers() = runBlocking {
        val slowBody = java.util.concurrent.atomic.AtomicBoolean()
        val ok = """{"environmentId":"env-1","orchestrationProtocolVersion":2}"""
        val host = Host(descriptor = { if (slowBody.get()) json(ok).throttleBody(1, 5, TimeUnit.SECONDS) else json(ok) })
        val events = java.util.concurrent.ConcurrentHashMap<Call, MutableList<String>>()
        fun record(call: Call, event: String) { if (call.request().url.encodedPath == "/.well-known/t3/environment") events.getOrPut(call) { java.util.Collections.synchronizedList(mutableListOf()) } += event }
        val http = OkHttpClient.Builder().eventListener(object : EventListener() {
            override fun responseHeadersEnd(call: Call, response: Response) = record(call, "headers")
            override fun canceled(call: Call) = record(call, "canceled")
            override fun callFailed(call: Call, ioe: java.io.IOException) = record(call, "failed")
            override fun callEnd(call: Call) = record(call, "end")
        }).build()
        val client = T3Client(scope, routeTimeoutMillis = { 2_000 }, socketProbeTimeoutMillis = 10_000, http = http).also { clients += it }
        connected(host, RouteKind.Lan, client)
        val socket = host.socket.await()
        val stream = host.configStream.await()
        val checksBefore = events.size
        host.stalled = true; slowBody.set(true)
        val send = scope.async { runCatching { client.sendMessage("fixture") } }
        val id = withTimeout(30_000) { host.dispatched.receive() }
        // The probe's host check got its headers and now waits on a body that trickles a byte every 5 s.
        val probe = withTimeout(30_000) {
            var found: Call? = null
            while (found == null) { found = events.entries.drop(checksBefore).firstOrNull { "headers" in it.value }?.key; if (found == null) delay(20) }
            found
        }
        host.stalled = false
        socket.send("""{"_tag":"Chunk","requestId":"$stream","values":[]}""")
        withTimeout(30_000) { while (events[probe].orEmpty().let { "canceled" !in it || ("failed" !in it && "end" !in it) }) delay(20) }
        assertEquals("The frame proved the socket alive", ConnectionStatus.Connected, client.state.value.connection)
        socket.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Success","value":{"sequence":1}}}""")
        assertTrue(withTimeout(30_000) { send.await() }.isSuccess)
    }

    @Test fun thisMachineOnAnUnsupportedProtocolOutranksASilentRoute() = runBlocking {
        val silent = Host(descriptor = { MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE) })
        val newer = Host(descriptor = { json("""{"environmentId":"env-1","orchestrationProtocolVersion":3}""") })
        val client = client(timeout = 300)
        try { client.connect(environment(silent.url), listOf(silent.route(RouteKind.Lan), newer.route(RouteKind.Tunnel))); fail("Incompatible") }
        catch (error: PairingException) {
            assertEquals("This environment does not support orchestration protocol 2", error.message)
            assertEquals(ConnectFailure.Identity, error.failure)
        }
        assertFalse(newer.tokenSent())
    }
}
