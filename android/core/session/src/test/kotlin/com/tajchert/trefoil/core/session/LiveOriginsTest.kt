package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.*
import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.SocketFactory

/** Requests after a pause start on a new connection, and a route's silent descriptor is asked for once more. */
class LiveOriginsTest {
    @get:Rule val timeout: Timeout = Timeout.seconds(60)
    private val now = AtomicLong(1_000)

    private fun withClient(hedgeMillis: Long = 30_000, block: suspend CoroutineScope.(ConnectHost, T3Client) -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val key = ConnectHost.dpopKey()
        ConnectHost().use { host ->
            val client = T3Client(scope, dpopKey = { key }, http = host.http(), elapsedMillis = now::get, descriptorHedgeMillis = hedgeMillis)
            try { block(host, client) } finally { client.close(); scope.cancel() }
        }
    }
    private val silent get() = MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
    private val RecordedRequest.isDescriptor get() = path == ConnectHost.DESCRIPTOR_PATH
    private fun ConnectHost.descriptors() = requests.filter { it.isDescriptor }
    /** A connect that ends at the session read, so its connection goes back to the pool. */
    private suspend fun T3Client.refusedBy(host: ConnectHost) {
        try { connect(host.environment(), host.routes(RouteKind.Lan)); fail("The session is refused") } catch (_: PairingException) { }
    }

    private fun url(value: String) = value.toHttpUrl()

    @Test fun aKnownOriginIsStaleAfterAPauseOrAFailure() {
        val origins = LiveOrigins(now::get)
        val url = url("https://host.example/a")
        origins.answered(url)
        assertFalse("Any path of the origin", origins.stale(url("https://host.example/b?c=d")))
        now.addAndGet(20_000); assertFalse(origins.stale(url))
        now.addAndGet(1); assertTrue(origins.stale(url))
        origins.answered(url); assertFalse(origins.stale(url))
        origins.failed(url); assertTrue(origins.stale(url))
        origins.forget(); assertFalse("Nothing pooled is left to distrust", origins.stale(url))
    }

    @Test fun anUnknownOriginIsJudgedByTheOtherSecureOnes() {
        val origins = LiveOrigins(now::get)
        val unknown = url("https://new.example/a"); val plain = url("http://192.168.1.9:3773/a")
        assertFalse("No connection was pooled yet", origins.stale(unknown)); assertFalse(origins.stale(plain))
        origins.answered(url("http://192.168.1.2:3773/a")); now.addAndGet(20_001)
        assertFalse("A plain origin says nothing about a secure one", origins.stale(unknown))
        origins.answered(url("https://a.example/")); assertFalse(origins.stale(unknown))
        now.addAndGet(20_001); origins.answered(url("https://b.example/"))
        assertTrue("One of them is old", origins.stale(unknown))
        assertFalse("A plain address shares no connection", origins.stale(plain))
    }

    @Test fun aFailureOfAnUnknownPlainAddressIsNotRemembered() {
        val origins = LiveOrigins(now::get)
        val plain = url("http://192.168.1.9:3773/a"); val secure = url("https://host.example/a")
        origins.failed(plain); assertFalse(origins.stale(plain))
        origins.answered(plain); origins.failed(plain); assertTrue(origins.stale(plain))
        origins.failed(secure); assertTrue(origins.stale(secure))
    }

    @Test fun aCancelledRequestCountsOnceItWasStuckAndNothingElseAnswered() {
        val origins = LiveOrigins(now::get)
        val url = url("https://host.example/a")
        origins.answered(url); now.addAndGet(5_000)
        var started = now.get()
        now.addAndGet(999); origins.cancelled(url, started); assertFalse("The caller only changed its mind", origins.stale(url))
        now.addAndGet(1); origins.cancelled(url, started); assertTrue(origins.stale(url))
        started = now.get(); now.addAndGet(2_000); origins.answered(url)
        origins.cancelled(url, started); assertFalse("A second request proved the host meanwhile", origins.stale(url))
    }

    @Test fun anAddressNeverAskedLeavesTheOtherConnectionsWarm() = ConnectHost().use { other ->
        withClient { host, client ->
            host.intercept = { if (it.isDescriptor) null else ConnectHost.json("{}", 403) }
            client.refusedBy(host)
            assertTrue(client.preflight("env", other.routes(RouteKind.Lan).single(), allowInsecureHttp = true, timeoutMillis = 30_000))
            client.refusedBy(host)
            assertEquals(listOf(0, 2), host.descriptors().map { it.sequenceNumber })
        }
    }

    @Test fun aPauseOfMoreThanTwentySecondsStartsANewConnection() = withClient { host, client ->
        host.intercept = { if (it.isDescriptor) null else ConnectHost.json("{}", 403) }
        client.refusedBy(host)
        now.addAndGet(19_000); client.refusedBy(host)
        assertEquals("Reused, a refusal is an answer", listOf(0, 2), host.descriptors().map { it.sequenceNumber })
        now.addAndGet(21_000); client.refusedBy(host)
        assertEquals(listOf(0, 2, 0), host.descriptors().map { it.sequenceNumber })
    }

    /** The pool closes its connections one by one; while it is held at the first, the second is dead but still in the pool. */
    @Test fun requestsTogetherAfterAPauseAllWaitForTheEviction() = runBlocking {
        for (firstGivesUp in listOf(false, true)) ConnectHost().use { first -> ConnectHost().use { second ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val closing = CompletableDeferred<Unit>(); val release = CountDownLatch(1)
            val sockets = ClosedBy { closing.complete(Unit); release.await(30, TimeUnit.SECONDS) }
            val client = T3Client(scope, http = first.http().newBuilder().socketFactory(sockets).build(), elapsedMillis = now::get)
            suspend fun ask(host: ConnectHost) = client.preflight("env", host.routes(RouteKind.Lan).single(), allowInsecureHttp = true, timeoutMillis = 30_000)
            try {
                assertTrue(ask(first)); assertTrue(ask(second))
                now.addAndGet(21_000)
                val one = async(Dispatchers.Default) { ask(first) }
                withTimeout(30_000) { closing.await() }
                if (firstGivesUp) one.cancel()
                val two = async(Dispatchers.Default) { ask(second) }
                // Long enough for a request that does not wait to reach its host.
                withTimeoutOrNull(500) { two.join() }
                release.countDown()
                assertTrue(two.await())
                if (!firstGivesUp) assertTrue(one.await())
                assertEquals("A new connection, given up: $firstGivesUp", listOf(0, 0), second.descriptors().map { it.sequenceNumber })
            } finally { release.countDown(); client.close(); scope.cancel() }
        } }
    }

    @Test fun theLiveSocketSurvivesTheEviction() = withClient { host, client ->
        client.connect(host.environment(), host.routes(RouteKind.Lan))
        val shell = host.nextShell()
        now.addAndGet(60_000)
        assertTrue(client.preflight("env", host.routes(RouteKind.Lan).single(), allowInsecureHttp = true, timeoutMillis = 30_000))
        host.chunk(shell, "${ConnectHost.snapshot(1, ConnectHost.thread("a"))}, ${ConnectHost.SYNCHRONIZED}")
        assertEquals(ConnectionStatus.Connected, client.state.value.connection)
    }

    @Test fun aSilentDescriptorIsAskedForOnceMore() = withClient(hedgeMillis = 50) { host, client ->
        val asked = AtomicInteger()
        host.intercept = { if (it.isDescriptor && asked.incrementAndGet() == 1) silent else null }
        client.connect(host.environment(), host.routes(RouteKind.Lan)); host.nextShell()
        assertEquals(ConnectionStatus.Connected, client.state.value.connection)
        assertEquals(listOf(0, 0), host.descriptors().map { it.sequenceNumber })
        assertTrue("No credential in either", host.descriptors().all { it.getHeader("Authorization") == null && it.getHeader("DPoP") == null })
        // Cancelling the silent one did not count against the host: the winner's connection carried the rest.
        assertEquals(listOf(1, 2), host.requests.filter { it.path == "/api/auth/session" || it.path.orEmpty().startsWith("/ws") }.map { it.sequenceNumber })
    }

    @Test fun aLosingRoutesHedgeLeavesTheWinnersSessionReadAlone() = ConnectHost().use { loser ->
        withClient(hedgeMillis = 50) { winner, client ->
            val hedged = CountDownLatch(2)
            loser.intercept = { hedged.countDown(); silent }
            // The winner's session read is under way, on its only connection, until the other route was asked twice.
            winner.intercept = { request -> if (request.path == "/api/auth/session") assertTrue(hedged.await(30, TimeUnit.SECONDS)); null }
            client.connect(winner.environment(), winner.routes(RouteKind.Lan) + loser.routes(RouteKind.Tunnel)); winner.nextShell()
            assertEquals(ConnectionStatus.Connected, client.state.value.connection)
            assertEquals(1, winner.count("GET session"))
            assertEquals("The eviction spared the connection in use", listOf(0, 1, 2), winner.requests.take(3).map { it.sequenceNumber })
            assertEquals(listOf(ConnectHost.DESCRIPTOR_PATH, ConnectHost.DESCRIPTOR_PATH), loser.requests.map { it.path })
            assertTrue("No credential for the loser", loser.requests.none { it.getHeader("Authorization") != null })
        }
    }

    /** Sockets that remember which thread closed them first. */
    private class ClosedBy(private val onClose: () -> Unit = {}) : SocketFactory() {
        val sockets = CopyOnWriteArrayList<Recorded>()
        inner class Recorded : Socket() {
            val closer = CompletableDeferred<String>()
            override fun close() { closer.complete(Thread.currentThread().name); onClose(); super.close() }
        }
        override fun createSocket(): Socket = Recorded().also { sockets += it }
        override fun createSocket(host: String?, port: Int): Socket = error("unused")
        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket = error("unused")
        override fun createSocket(host: InetAddress?, port: Int): Socket = error("unused")
        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket = error("unused")
    }

    /** In the app the caller is the main thread, where closing a TLS connection is not allowed. */
    @Test fun idleConnectionsAreNeverClosedOnTheCallersThread() = runBlocking {
        val caller = Executors.newSingleThreadExecutor { Thread(it, "caller") }.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            for (resumed in listOf(false, true)) ConnectHost().use { host ->
                val factory = ClosedBy()
                val client = T3Client(scope, http = host.http().newBuilder().socketFactory(factory).build(), elapsedMillis = now::get)
                try {
                    withContext(caller) {
                        suspend fun ask() = assertTrue(client.preflight("env", host.routes(RouteKind.Lan).single(), allowInsecureHttp = true, timeoutMillis = 30_000))
                        if (resumed) { client.connect(host.environment(), host.routes(RouteKind.Lan)); host.nextShell() }
                        ask()
                        val idle = factory.sockets.last()
                        // This host answers no ping, so the resume check evicts; otherwise the pause does.
                        if (resumed) assertFalse(client.verifyResumedLink(30_000)) else { now.addAndGet(21_000); ask() }
                        val closer = withTimeout(30_000) { idle.closer.await() }
                        assertFalse(closer, closer.startsWith("caller"))
                    }
                } finally { client.close() }
            }
        } finally { scope.cancel(); caller.close() }
    }

    @Test fun onlyTheDescriptorIsHedged() = withClient(hedgeMillis = 1) { host, client ->
        val tickets = CompletableDeferred<Unit>(); val sessions = CompletableDeferred<Unit>()
        // Each answer comes long after the hedge delay.
        host.intercept = { request ->
            if (request.path == "/api/auth/session") ConnectHost.json("""{"authenticated":true,"permissions":["orchestration:read"]}""").setHeadersDelay(100, java.util.concurrent.TimeUnit.MILLISECONDS).also { sessions.complete(Unit) }
            else if (request.path.orEmpty().contains("websocket-ticket")) ConnectHost.json("""{"ticket":"fixture-ticket"}""").setHeadersDelay(100, java.util.concurrent.TimeUnit.MILLISECONDS).also { tickets.complete(Unit) }
            else null
        }
        client.connect(host.environment(AccessTokenType.DPoP), host.routes(RouteKind.Tunnel)); host.nextShell()
        assertTrue(tickets.isCompleted && sessions.isCompleted)
        assertEquals(1, host.count("GET session")); assertEquals(1, host.count("POST ticket")); assertEquals(1, host.count("WS upgrade"))
        assertTrue(host.descriptors().size <= 2)
    }

    @Test fun anEarlyFailureIsReportedWithoutASecondRequest() = runBlocking {
        val calls = AtomicInteger()
        try { hedged(30_000) { calls.incrementAndGet(); throw IOException("refused") }; fail("It failed") } catch (error: IOException) { assertEquals("refused", error.message) }
        assertEquals(1, calls.get())
        assertEquals("quick", hedged(30_000) { calls.incrementAndGet(); "quick" })
        assertEquals(2, calls.get())
    }

    @Test fun theFirstSuccessWinsAndTheOtherIsCancelled() = runBlocking {
        for (winner in 1..2) {
            val calls = AtomicInteger(); val both = CompletableDeferred<Unit>(); val cancelled = CompletableDeferred<Int>()
            val result = hedged(1) {
                val call = calls.incrementAndGet()
                if (call == 2) both.complete(Unit)
                both.await()
                if (call == winner) call else try { awaitCancellation() } finally { cancelled.complete(call) }
            }
            assertEquals(winner, result); assertEquals(3 - winner, cancelled.await()); assertEquals(2, calls.get())
        }
    }

    @Test fun itFailsOnlyWhenBothFailed() = runBlocking {
        for (fails in listOf(setOf(1), setOf(2), setOf(1, 2))) {
            val calls = AtomicInteger(); val both = CompletableDeferred<Unit>(); val failed = CompletableDeferred<Unit>()
            val result = try {
                hedged(1) {
                    val call = calls.incrementAndGet()
                    if (call == 2) both.complete(Unit)
                    both.await()
                    if (call in fails) { failed.complete(Unit); throw IOException("call") }
                    failed.await(); yield(); call
                }
            } catch (_: IOException) { null }
            assertEquals(if (fails.size == 2) null else 3 - fails.single(), result); assertEquals(2, calls.get())
        }
    }
}
