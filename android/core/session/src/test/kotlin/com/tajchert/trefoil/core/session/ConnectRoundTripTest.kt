package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * Counts the round trips a cold connect needs until its shell rows are current, per kind of address and sign-in. Nothing is
 * timed: what waited for what is read from the order in which requests arrive at a host that holds its config back.
 */
class ConnectRoundTripTest {
    @get:Rule val timeout: Timeout = Timeout.seconds(120)

    /**
     * Each serial request is one round trip; a new connection adds one for TCP, and one more for TLS 1.3. The config and the
     * shell are one together when the shell was asked for while the config was held, else two.
     */
    private fun ConnectHost.roundTrips(): Int {
        val seen = events.takeWhile { it.name != "SUB shell" }
        // Background reads of the connection that recorded the cursor may still arrive; they are no part of this connect.
        val requests = seen.filter { it.name in setOf("GET descriptor", "GET session", "POST ticket", "WS upgrade") }
        return requests.size + requests.count { it.newConnection } * (if (tls) 2 else 1) + 1 + seen.count { it.name == "CONFIG answered" }
    }

    /** Connects a new client (nothing pooled) until its shell is asked for; [cursor] gives it rows it can resume. */
    private fun measure(tls: Boolean, kind: RouteKind, tokenType: AccessTokenType, cursor: Boolean): Int = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val key = ConnectHost.dpopKey()
        ConnectHost(tls).use { host ->
            fun client() = T3Client(scope, dpopKey = { key }, http = host.http())
            val client = client()
            try {
                if (cursor) {
                    val seeding = client()
                    seeding.connect(host.environment(tokenType), host.routes(kind))
                    host.chunk(host.nextShell(), "${ConnectHost.snapshot(10, ConnectHost.thread("a"))}, ${ConnectHost.SYNCHRONIZED}")
                    assertTrue(client.restoreShell(seeding.shellCacheEntry("env")!!))
                    seeding.close()
                    host.events.clear()
                }
                host.holdConfig = true
                val connecting = async { client.connect(host.environment(tokenType), host.routes(kind)) }
                val config = host.nextConfig()
                // A shell that waits for the config never arrives while it is held.
                val early = withTimeoutOrNull(500) { host.shells.receive() }
                host.answerConfig(config)
                val shell = early ?: host.nextShell()
                assertEquals(if (cursor) 10L else null, shell.afterSequence)
                connecting.await()
                host.roundTrips()
            } finally { client.close(); scope.cancel() }
        }
    }

    private fun connected(host: ConnectHost, tokenType: AccessTokenType, kind: RouteKind) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val key = ConnectHost.dpopKey()
        val client = T3Client(scope, dpopKey = { key }, http = host.http())
        try {
            client.connect(host.environment(tokenType), host.routes(kind))
            host.nextShell()
            assertEquals(ConnectionStatus.Connected, client.state.value.connection)
            host.requests.filter { it.path.orEmpty().substringBefore("?") in setOf(ConnectHost.DESCRIPTOR_PATH, "/api/auth/session", "/api/auth/websocket-ticket/rpc", "/ws") }.map { it.sequenceNumber }
        } finally { client.close(); scope.cancel() }
    }

    @Test fun theSocketReusesTheConnectionThatVerifiedTheHost() {
        for (tls in listOf(false, true)) {
            ConnectHost(tls).use { assertEquals(listOf(0, 1, 2), connected(it, AccessTokenType.Bearer, RouteKind.Public)) }
            ConnectHost(tls).use { assertEquals("With its ticket", listOf(0, 1, 2, 3), connected(it, AccessTokenType.DPoP, RouteKind.Tunnel)) }
        }
    }

    @Test fun aHostThatClosesAfterEachAnswerStillConnects() = ConnectHost().use { host ->
        host.intercept = { request ->
            when (request.path) {
                ConnectHost.DESCRIPTOR_PATH -> ConnectHost.json(host.descriptor)
                "/api/auth/session" -> ConnectHost.json("""{"authenticated":true,"permissions":["orchestration:read"]}""")
                else -> null
            }?.setHeader("Connection", "close")?.setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AT_END)
        }
        assertEquals(listOf(0, 0, 0), connected(host, AccessTokenType.Bearer, RouteKind.Lan))
    }

    @Test fun bearerOverHttpsWithoutACursor() = assertEquals(6, measure(tls = true, RouteKind.Public, AccessTokenType.Bearer, cursor = false))
    @Test fun bearerOverHttpsResuming() = assertEquals(7, measure(tls = true, RouteKind.Public, AccessTokenType.Bearer, cursor = true))
    @Test fun dpopOverATunnelResuming() = assertEquals(8, measure(tls = true, RouteKind.Tunnel, AccessTokenType.DPoP, cursor = true))
    @Test fun dpopOverDirectHttpsResuming() = assertEquals(8, measure(tls = true, RouteKind.Public, AccessTokenType.DPoP, cursor = true))
    @Test fun bearerOverPlainHttpResuming() = assertEquals(6, measure(tls = false, RouteKind.Lan, AccessTokenType.Bearer, cursor = true))
}
