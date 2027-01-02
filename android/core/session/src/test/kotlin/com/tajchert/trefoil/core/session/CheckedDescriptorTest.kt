package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.atomic.AtomicLong

/** When a connect may use the descriptor its host check just read, and when it has to ask again before the credential goes out. */
class CheckedDescriptorTest {
    @get:Rule val timeout: Timeout = Timeout.seconds(120)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val clients = mutableListOf<T3Client>()
    private val now = AtomicLong(100_000)
    private val stranger = ConnectHost.describe().replace("\"env\"", "\"someone-else\"")

    @After fun stop() { clients.forEach { it.close() }; scope.cancel() }

    private fun client(http: OkHttpClient, headStart: (Boolean) -> Long = ::routeHeadStartMillis) =
        T3Client(scope, http = http, elapsedMillis = now::get, headStartMillis = headStart, networkChangeGraceMillis = { 0 }).also { clients += it }
    private val ConnectHost.reads get() = count("GET descriptor")
    private val ConnectHost.sessions get() = count("GET session")
    private fun ConnectHost.route(kind: RouteKind) = routes(kind).single()

    /** Connected, then on another network, where the host answers the check while the old socket stays silent. */
    private suspend fun ConnectHost.switched(client: T3Client, environment: SavedEnvironment = environment(), routes: List<EnvironmentRoute> = routes(RouteKind.Public)) {
        client.connect(environment, routes)
        events.clear()
        client.networkChanged()
        assertFalse(client.verifyLinkAfterNetworkChange(60_000, routes))
        assertEquals(1, reads)
    }

    @Test fun theReconnectAfterANetworkChangeUsesTheHostChecksAnswer() = runBlocking {
        for (tls in listOf(true, false)) ConnectHost(tls).use { host ->
            val client = client(host.http())
            host.switched(client)
            client.connect(host.environment(), host.routes(RouteKind.Public))
            assertEquals(ConnectionStatus.Connected, client.state.value.connection)
            assertEquals("The check's read only", 1, host.reads)
            assertEquals(1, host.sessions)
        }
    }

    @Test fun aSwitchToAPreflightedRouteAndAReconnectOnResumeUseItToo() = runBlocking {
        ConnectHost(tls = true).use { host ->
            val client = client(host.http())
            assertTrue(client.preflight("env", host.route(RouteKind.Public), allowInsecureHttp = false, timeoutMillis = 30_000))
            client.connect(host.environment(), host.routes(RouteKind.Public))
            assertEquals(1, host.reads)
            host.events.clear()
            assertFalse(client.verifyResumedLink(60_000))
            client.connect(host.environment(), host.routes(RouteKind.Public))
            assertEquals(1, host.reads)
        }
    }

    @Test fun itServesOneConnectForOneSecondOnTheNetworkItWasReadOn() = runBlocking {
        ConnectHost(tls = true).use { host ->
            val client = client(host.http())
            suspend fun reconnect(): Int { val before = host.reads; client.connect(host.environment(), host.routes(RouteKind.Public)); return host.reads - before }
            host.switched(client)
            assertEquals(0, reconnect())
            assertEquals("Used once", 1, reconnect())
            host.switched(client); now.addAndGet(1_000)
            assertEquals(0, reconnect())
            host.switched(client); now.addAndGet(1_001)
            assertEquals("Too old", 1, reconnect())
            host.switched(client); client.networkChanged()
            assertEquals("Another network", 1, reconnect())
        }
    }

    @Test fun anotherMachineAfterASecondSwitchNeverGetsTheToken() = runBlocking {
        ConnectHost().use { host ->
            val client = client(host.http())
            host.switched(client)
            client.networkChanged()
            host.descriptor = stranger
            try { client.connect(host.environment(), host.routes(RouteKind.Public)); fail("Another machine") }
            catch (error: PairingException) { assertEquals(ConnectFailure.Identity, error.failure) }
            assertEquals(0, host.sessions); assertEquals(0, host.count("WS upgrade"))
        }
    }

    @Test fun aSwitchDuringTheReadVoidsItsAnswer() = runBlocking {
        ConnectHost(tls = true).use { host ->
            val client = client(host.http())
            host.intercept = { if (it.path == ConnectHost.DESCRIPTOR_PATH) client.networkChanged(); null }
            assertTrue(client.preflight("env", host.route(RouteKind.Public), allowInsecureHttp = false, timeoutMillis = 30_000))
            host.intercept = { null }
            client.connect(host.environment(), host.routes(RouteKind.Public))
            assertEquals(2, host.reads)
        }
    }

    /** The connect holds the answer while it waits for a better route; a switch or a second's wait there voids it as well. */
    @Test fun anAnswerVoidedWhileABetterRouteIsAwaitedIsReadAgain() = runBlocking {
        for (void in listOf<(T3Client) -> Unit>({ it.networkChanged() }, { now.addAndGet(1_001) })) ConnectHost().use { host ->
            ConnectHost().use { silent ->
                silent.intercept = { okhttp3.mockwebserver.MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.NO_RESPONSE) }
                lateinit var client: T3Client
                client = client(host.http()) { void(client); host.descriptor = stranger; 50 }
                assertTrue(client.preflight("env", host.route(RouteKind.Tunnel), allowInsecureHttp = false, timeoutMillis = 30_000))
                try { client.connect(host.environment(), listOf(silent.route(RouteKind.Lan), host.route(RouteKind.Tunnel))); fail("Another machine") }
                catch (error: PairingException) { }
                assertEquals(2, host.reads); assertEquals(0, host.sessions)
            }
        }
    }

    @Test fun aPlainHttpLanAddressAndAnSshForwardAreAlwaysAskedAgain() = runBlocking {
        ConnectHost().use { host ->
            // A private address that leads to the fixture host.
            val lan = host.http().newBuilder().socketFactory(object : javax.net.SocketFactory() {
                override fun createSocket(): Socket = object : Socket() {
                    override fun connect(endpoint: SocketAddress, timeout: Int) = super.connect(InetSocketAddress("localhost", (endpoint as InetSocketAddress).port), timeout)
                }
                override fun createSocket(host: String, port: Int) = throw UnsupportedOperationException()
                override fun createSocket(host: String, port: Int, local: java.net.InetAddress, localPort: Int) = throw UnsupportedOperationException()
                override fun createSocket(host: java.net.InetAddress, port: Int) = throw UnsupportedOperationException()
                override fun createSocket(host: java.net.InetAddress, port: Int, local: java.net.InetAddress, localPort: Int) = throw UnsupportedOperationException()
            }).build()
            val address = "http://192.168.1.20:${host.server.port}/"
            val environment = host.environment().copy(baseUrl = address, allowInsecureHttp = true)
            val routes = listOf(EnvironmentRoute(RouteKind.Lan, address, RouteSource.Paired))
            val client = client(lan)
            host.switched(client, environment, routes)
            host.descriptor = stranger
            try { client.connect(environment, routes); fail("Another machine") } catch (_: PairingException) { }
            assertEquals(2, host.reads); assertEquals(0, host.sessions)
        }
        ConnectHost().use { host ->
            val client = client(host.http())
            host.switched(client)
            client.connect(host.environment(), host.routes(RouteKind.Ssh))
            assertEquals(2, host.reads)
        }
    }

    @Test fun itBelongsToOneEnvironmentAndOneOriginAndTheLastCheckCounts() {
        val kept = CheckedDescriptors(now::get)
        val empty = JsonObject(emptyMap())
        val base = "https://desk.test/".toHttpUrl()
        fun remember(descriptor: JsonObject? = empty, url: String = "https://desk.test/") = kept.remember("env", url.toHttpUrl(), descriptor, kept.network)
        remember()
        assertNull(kept.take("other", base))
        for (url in listOf("https://desk.test:8443/", "http://desk.test/", "https://other.test/")) assertNull(url, kept.take("env", url.toHttpUrl()))
        assertNotNull(kept.take("env", base))
        remember(); remember(descriptor = null)
        assertNull("The last check failed", kept.take("env", base))
        remember(); now.addAndGet(-1)
        assertNull("The clock went back", kept.take("env", base))
        for (url in listOf("http://192.168.1.20:3773/", "http://100.101.102.103:3773/", "http://desk.tail1234.ts.net/", "http://127.evil.test/")) {
            remember(url = url)
            assertNull(url, kept.take("env", url.toHttpUrl()))
        }
    }
}
