package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/** A slim shell from the on-device cache resumes after a restart, with its cut, and only against a slim server. */
class SlimShellCacheTest {
    @get:Rule val timeout: Timeout = Timeout.seconds(60)
    private val cut = "2026-11-01T00:00:00Z"
    private val slim = """{"shellThreadFamilies":true,"shellOlderSettled":true}"""
    private val complete = """{"shellThreadFamilies":true}"""

    private fun older(count: Int) = ""","olderSettled":{"before":"$cut","asOfSequence":10,"counts":[{"projectId":"p","count":$count}]}"""
    private suspend fun T3Client.connectTo(host: ConnectHost): ConnectHost.Shell {
        connect(host.environment(), host.routes(RouteKind.Lan)); return host.nextShell()
    }
    /** What the app stores after a synchronized connect to a server with [capabilities], as read back from disk. */
    private suspend fun CoroutineScope.stored(host: ConnectHost, capabilities: String): CachedShell {
        host.descriptor = ConnectHost.describe(capabilities = capabilities)
        val client = T3Client(this, http = host.http())
        return try {
            val shell = client.connectTo(host)
            host.chunk(shell, "${ConnectHost.snapshot(10, ConnectHost.thread("a"), extra = if (capabilities == slim) older(3) else "")}, ${ConnectHost.SYNCHRONIZED}")
            ShellCacheCodec.decode(ShellCacheCodec.encode(client.shellCacheEntry("env")!!)!!, "env")!!
        } finally { client.close() }
    }
    private fun test(block: suspend CoroutineScope.(ConnectHost, T3Client, CoroutineScope) -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        ConnectHost().use { host ->
            val client = T3Client(scope, http = host.http())
            try { block(host, client, scope) } finally { client.close(); scope.cancel() }
        }
    }

    @Test fun aRestoredSlimShellCatchesUpAndStillLoadsOlderThreads() = test { host, client, scope ->
        val cached = scope.stored(host, slim)
        assertEquals(true, cached.cursor?.slim); assertEquals(CachedOlderSettled(cut, mapOf("p" to 3)), cached.olderSettled)
        assertTrue(client.restoreShell(cached))
        val shell = client.connectTo(host)
        assertEquals(10L, shell.afterSequence)
        assertEquals(true, shell.input["omitOlderSettled"]?.jsonPrimitive?.booleanOrNull)
        host.chunk(shell, "${ConnectHost.updated(11, "b")}, ${ConnectHost.SYNCHRONIZED}")
        val state = client.state.value
        assertEquals(setOf("a", "b"), state.threads.map { it.id }.toSet())
        assertEquals("No family was read yet", emptySet<String>(), state.familiesRead)
        assertEquals(OlderSettledThreads(cut, olderSettledMillis(cut)!!, mapOf("p" to 3)), state.olderSettled)
        // The host does not answer the page; that it was asked below the restored cut is what counts.
        val load = scope.launch { client.loadOlderSettledThreads("p") }
        withTimeout(30_000) { client.state.first { it.olderSettled?.pages?.get("p")?.status == OlderSettledStatus.Loading } }
        load.cancel()
        assertEquals(11L, client.shellCacheEntry("env")!!.cursor?.sequence)
    }

    @Test fun slimAndCompleteRowsNeverResumeEachOther() {
        for ((before, after) in listOf(slim to complete, complete to slim)) test { host, client, scope ->
            val cached = scope.stored(host, before)
            assertEquals(before == slim, cached.cursor!!.slim)
            assertTrue(client.restoreShell(cached))
            host.descriptor = ConnectHost.describe(capabilities = after)
            assertNull(client.connectTo(host).afterSequence)
        }
    }

    @Test fun aRestoredCompleteShellStillResumes() = test { host, client, scope ->
        val cached = scope.stored(host, complete)
        assertNull(cached.olderSettled)
        assertTrue(client.restoreShell(cached))
        assertNull("Complete rows need no family read", client.connectTo(host).let { assertEquals(10L, it.afterSequence); client.state.value.familiesRead })
    }

    @Test fun aSlimCursorWithoutItsCutLoadsInFull() = test { host, client, scope ->
        assertTrue(client.restoreShell(scope.stored(host, slim).copy(olderSettled = null)))
        assertNull(client.connectTo(host).afterSequence)
    }
}
