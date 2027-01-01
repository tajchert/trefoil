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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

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

    @Test fun anOriginIsStaleUntilItAnswersAndAfterAPause() {
        val origins = LiveOrigins(now::get)
        val url = "https://host.example/a".toHttpUrl()
        assertTrue(origins.stale(url))
        origins.answered(url)
        assertFalse("Any path of the origin", origins.stale("https://host.example/b?c=d".toHttpUrl()))
        assertTrue(origins.stale("https://host.example:8443/a".toHttpUrl()))
        now.addAndGet(20_000); assertFalse(origins.stale(url))
        now.addAndGet(1); assertTrue(origins.stale(url))
        origins.answered(url); origins.failed(url); assertTrue(origins.stale(url))
    }

    @Test fun aPauseOfMoreThanTwentySecondsStartsANewConnection() = withClient { host, client ->
        host.intercept = { if (it.isDescriptor) null else ConnectHost.json("{}", 403) }
        client.refusedBy(host)
        now.addAndGet(19_000); client.refusedBy(host)
        assertEquals("Reused, a refusal is an answer", listOf(0, 2), host.descriptors().map { it.sequenceNumber })
        now.addAndGet(21_000); client.refusedBy(host)
        assertEquals(listOf(0, 2, 0), host.descriptors().map { it.sequenceNumber })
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
