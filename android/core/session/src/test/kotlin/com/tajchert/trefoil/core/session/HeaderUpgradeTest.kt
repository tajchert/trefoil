package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.protocol.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicLong

/** A DPoP session on a direct address signs in on the WebSocket upgrade itself, and falls back to a ticket where that fails. */
class HeaderUpgradeTest {
    @get:Rule val timeout: Timeout = Timeout.seconds(60)
    private val now = AtomicLong(5_000)

    private fun withClient(patienceMillis: Long = 30_000, block: suspend CoroutineScope.(ConnectHost, T3Client) -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val key = ConnectHost.dpopKey()
        ConnectHost().use { host ->
            val client = T3Client(scope, dpopKey = { key }, http = host.http(), elapsedMillis = now::get, headerSocketPatienceMillis = patienceMillis)
            try { block(host, client) } finally { client.close(); scope.cancel() }
        }
    }
    private suspend fun T3Client.connectTo(host: ConnectHost, kind: RouteKind = RouteKind.Lan) {
        connect(host.environment(AccessTokenType.DPoP), host.routes(kind)); host.nextShell()
        assertEquals(ConnectionStatus.Connected, state.value.connection)
    }
    private val RecordedRequest.isUpgrade get() = path.orEmpty().startsWith("/ws")
    private val RecordedRequest.byHeaders get() = isUpgrade && getHeader("DPoP") != null
    private fun ConnectHost.upgrades() = requests.filter { it.isUpgrade }
    private fun claims(proof: String) = EffectRpc.json.parseToJsonElement(Base64.getUrlDecoder().decode(proof.split(".")[1]).decodeToString()).jsonObject

    @Test fun aDirectAddressNeedsNoTicket() = withClient { host, client ->
        client.connectTo(host)
        assertEquals(0, host.count("POST ticket"))
        val upgrade = host.upgrades().single()
        assertEquals("DPoP fixture-token", upgrade.getHeader("Authorization"))
        assertNull(upgrade.requestUrl!!.queryParameter("wsTicket")); assertNull(upgrade.requestUrl!!.queryParameter("dpop"))
        val proof = claims(upgrade.getHeader("DPoP")!!)
        assertEquals("GET", proof.string("htm"))
        assertEquals(host.server.url("/ws").toString(), proof.string("htu"))
        assertEquals(Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest("fixture-token".encodeToByteArray())), proof.string("ath"))
    }

    @Test fun aTunnelStillUsesATicket() = withClient { host, client ->
        client.connectTo(host, RouteKind.Tunnel)
        assertEquals(1, host.count("POST ticket"))
        assertEquals(listOf(false), host.upgrades().map { it.byHeaders })
        assertNull(host.upgrades().single().getHeader("Authorization"))
    }

    @Test fun everyAttemptSignsAFreshProof() = withClient { host, client ->
        client.connectTo(host); client.disconnect(); client.connectTo(host)
        assertEquals(2, host.upgrades().map { claims(it.getHeader("DPoP")!!).string("jti") }.toSet().size)
    }

    @Test fun aRefusedOriginUsesTicketsForAnHour() = withClient { host, client ->
        host.intercept = { if (it.byHeaders) MockResponse().setResponseCode(403) else null }
        client.connectTo(host)
        assertEquals(listOf(true, false), host.upgrades().map { it.byHeaders })
        client.disconnect(); now.addAndGet(3_599_999)
        client.connectTo(host)
        assertEquals("Straight to the ticket", listOf(true, false, false), host.upgrades().map { it.byHeaders })
        client.disconnect(); now.addAndGet(1)
        host.intercept = { null }
        client.connectTo(host)
        assertEquals("The headers are tried again", listOf(true, false, false, true), host.upgrades().map { it.byHeaders })
        assertEquals(2, host.count("POST ticket"))
    }

    @Test fun aProxyThatBreaksTheUpgradeLeavesItToTheTicket() {
        val answers = listOf(MockResponse().setResponseCode(502), MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        for (answer in answers) withClient { host, client ->
            host.intercept = { if (it.byHeaders) answer else null }
            client.connectTo(host)
            assertEquals(1, host.count("POST ticket"))
            client.disconnect(); host.intercept = { null }
            client.connectTo(host)
            // OkHttp itself may repeat an upgrade dropped on a reused connection, so only the last one is compared.
            assertTrue("It says nothing about the headers, so they are tried again", host.upgrades().last().byHeaders)
            assertEquals(1, host.count("POST ticket"))
        }
    }

    @Test fun aSilentUpgradeGivesWayAndItsEndLeavesTheNewSocketConnected() = withClient(patienceMillis = 100) { host, client ->
        host.intercept = { if (it.byHeaders) MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE) else null }
        client.connectTo(host)
        assertEquals(listOf(true, false), host.upgrades().map { it.byHeaders })
        // The abandoned socket failed when it was cancelled, before the ticketed one opened.
        assertEquals(ConnectionStatus.Connected, client.state.value.connection)
        client.disconnect(); client.connectTo(host)
        assertEquals(listOf(true, false, false), host.upgrades().map { it.byHeaders })
    }

    @Test fun aFailureTheTicketSharesIsNotRemembered() = withClient { host, client ->
        host.intercept = { if (it.isUpgrade || it.path.orEmpty().contains("websocket-ticket")) MockResponse().setResponseCode(503) else null }
        try { client.connect(host.environment(AccessTokenType.DPoP), host.routes(RouteKind.Lan)); fail("The host is down") } catch (_: PairingException) { }
        host.intercept = { null }; host.requests.clear()
        client.connectTo(host)
        assertEquals(listOf(true), host.upgrades().map { it.byHeaders })
    }

    @Test fun anOpenedHeaderSocketClearsTheRefusal() {
        val memory = HeaderUpgradeMemory(now::get, ttlMillis = 100)
        memory.refused("http://a:1")
        assertTrue(memory.usesTicket("http://a:1")); assertFalse(memory.usesTicket("http://b:1"))
        memory.worked("http://a:1"); assertFalse(memory.usesTicket("http://a:1"))
    }
}
