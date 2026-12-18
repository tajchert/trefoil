package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test

/** Opened threads persisted through [ThreadDiskCache]: a fresh client (cold start) repaints them, and the live stream wins. */
class ThreadDiskSessionTest {
    private class Fixture(val store: MemoryThreadDiskStore = MemoryThreadDiskStore(), quietMillis: Long = 60_000) : AutoCloseable {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val cache = ThreadDiskCache(store, scope, quietMillis = quietMillis)
        val client = T3Client(scope, threadDiskCache = cache)
        val server = MockWebServer()
        val shells = Channel<Pair<WebSocket, String>>(Channel.UNLIMITED)
        val threads = Channel<Pair<WebSocket, String>>(Channel.UNLIMITED)
        val acks = Channel<String>(Channel.UNLIMITED)
        val configurations = Channel<Pair<WebSocket, String>>(Channel.UNLIMITED)
        @Volatile var holdConfiguration = false
        init {
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when {
                    request.path == "/.well-known/t3/environment" -> json("""{"environmentId":"env","orchestrationProtocolVersion":2}""")
                    request.path == "/api/auth/session" -> json("""{"authenticated":true,"permissions":["orchestration:read","orchestration:operate"]}""")
                    request.path.orEmpty().startsWith("/api/auth/websocket-ticket") -> json("""{"ticket":"fixture"}""")
                    request.path.orEmpty().startsWith("/ws?") -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val frame = EffectRpc.decode(text).single()
                            val id = frame.string("id")
                            if (frame.string("_tag") == "Ack") { acks.trySend(frame.string("requestId")); return }
                            if (frame.string("_tag") != "Request") return
                            when (frame.string("tag")) {
                                "subscribeServerConfig" -> if (holdConfiguration) { configurations.trySend(webSocket to id); Unit }
                                    else webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[{"version":1,"type":"snapshot","config":{"providers":[]}}]}""")
                                "orchestration.subscribeShell" -> shells.trySend(webSocket to id)
                                "orchestration.subscribeThread" -> threads.trySend(webSocket to id)
                                else -> Unit
                            }
                        }
                    })
                    else -> MockResponse().setResponseCode(404)
                }
            }
            server.start()
        }
        fun environment() = SavedEnvironment("env", "Fixture", server.url("/").toString(), "fixture-token")
        suspend fun connect(): Pair<WebSocket, String> { client.connect(environment()); return withTimeout(30_000) { shells.receive() } }
        suspend fun chunk(stream: Pair<WebSocket, String>, values: String) {
            stream.first.send("""{"_tag":"Chunk","requestId":"${stream.second}","values":[$values]}""")
            withTimeout(30_000) { while (acks.receive() != stream.second) {} }
        }
        suspend fun shell(stream: Pair<WebSocket, String>) = chunk(stream, """{"kind":"snapshot","snapshot":{"projects":[{"id":"p","title":"Project","workspaceRoot":"/fixture"}],"threads":[{"id":"t","projectId":"p","title":"T","status":"idle"},{"id":"u","projectId":"p","title":"U","status":"idle"}]}}, {"kind":"synchronized"}""")
        suspend fun threadSnapshot(stream: Pair<WebSocket, String>, text: String) = chunk(stream, """{"kind":"snapshot","projection":{"messages":[{"id":"m","role":"assistant","text":"$text"}],"turnItems":[],"runs":[],"runtimeRequests":[]}}, {"kind":"synchronized"}""")
        override fun close() { client.close(); scope.cancel(); server.shutdown() }
        companion object { fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body) }
    }

    /** Opens thread "t" live with [text], leaves it for "u" (which writes "t"), and returns the store. */
    private suspend fun persistedThread(text: String): MemoryThreadDiskStore {
        val store = MemoryThreadDiskStore()
        Fixture(store).use { f ->
            f.shell(f.connect()); f.client.selectThread("t")
            f.threadSnapshot(withTimeout(30_000) { f.threads.receive() }, text)
            assertTrue("Nothing is written while the thread stays open and quiet period has not passed", store.entries.isEmpty())
            f.client.selectThread("u")
            withTimeout(10_000) { while (store.entries.isEmpty()) delay(10) }
        }
        return store
    }

    @Test fun leavingAThreadWritesItAndAColdStartRepaintsItReadOnlyUntilTheLiveSnapshotWins() = runBlocking {
        val store = persistedThread("Persisted reply")
        assertEquals(setOf("env" to "t"), store.entries.keys)
        Fixture(store).use { f ->
            f.shell(f.connect())
            f.client.selectThread("t")
            val cached = f.client.state.value
            assertEquals("Persisted reply", cached.messages.single().text)
            assertFalse(cached.canWrite); assertFalse(cached.canSteer); assertFalse(cached.canStop)
            f.threadSnapshot(withTimeout(30_000) { f.threads.receive() }, "Live reply")
            assertEquals("Live reply", f.client.state.value.messages.single().text)
            assertTrue(f.client.state.value.canWrite)
            f.client.selectThread("u")
            withTimeout(10_000) { while (store.entries["env" to "t"]?.projection.toString().contains("Live reply").not()) delay(10) }
        }
    }

    @Test fun aColdStartShowsThePersistedThreadWhileStillConnectingAndOfflineWithWritesDisabled() = runBlocking {
        val store = persistedThread("Offline reply")
        Fixture(store).use { f ->
            f.holdConfiguration = true
            val connecting = f.scope.async { runCatching { f.connect() } }
            withTimeout(30_000) { f.configurations.receive() }
            assertEquals(ConnectionStatus.Connecting, f.client.state.value.connection)
            f.client.selectThread("t")
            assertEquals("Offline reply", f.client.state.value.messages.single().text)
            assertFalse(f.client.state.value.canWrite)
            connecting.cancel()
        }
        Fixture(store).use { f ->
            // Offline: the connection came up far enough to know the machine and then dropped, before any thread was opened.
            f.holdConfiguration = true
            val connecting = f.scope.async { runCatching { f.connect() } }
            withTimeout(30_000) { f.configurations.receive() }
            f.client.disconnect(); connecting.cancel()
            assertNotEquals(ConnectionStatus.Connected, f.client.state.value.connection)
            f.client.selectThread("t")
            assertEquals("Offline reply", f.client.state.value.messages.single().text)
            assertFalse(f.client.state.value.canWrite)
            try { f.client.sendMessage("Must stay local"); fail("Offline writes must fail") } catch (_: IllegalStateException) { }
        }
    }

    @Test fun aSlowDiskReadForAnEarlierTapNeverOverridesALaterSelection() = runBlocking {
        val store = persistedThread("Slow reply")
        store.readDelays = mapOf("t" to 300L)
        Fixture(store).use { f ->
            f.shell(f.connect())
            val slow = async { f.client.selectThread("t") }
            delay(50)
            f.client.selectThread("u")
            slow.await()
            assertEquals("u", f.client.state.value.selectedThreadId)
            assertTrue(f.client.state.value.messages.isEmpty())
        }
    }

    @Test fun aDeletedThreadLosesItsPersistedWindow() = runBlocking {
        val store = persistedThread("Deleted reply")
        Fixture(store).use { f ->
            f.shell(f.connect())
            f.client.selectThread("t")
            val stream = withTimeout(30_000) { f.threads.receive() }
            f.threadSnapshot(stream, "Live reply")
            f.chunk(stream, """{"kind":"event","event":{"type":"thread.deleted","threadId":"t","occurredAt":"2026-12-18T10:00:00Z","payload":{"threadId":"t"}}}""")
            withTimeout(10_000) { while (store.entries.isNotEmpty()) delay(10) }
        }
    }

    @Test fun aCompleteShellSnapshotDropsWindowsOfThreadsItNoLongerLists() = runBlocking {
        val store = persistedThread("Listed reply")
        val gone = CachedThreadWindow("env", "gone", buildJsonObject { }, 1L)
        assertTrue(store.write(gone, store.ticket("env")))
        Fixture(store).use { f ->
            f.shell(f.connect())
            withTimeout(10_000) { while (("env" to "gone") in store.entries) delay(10) }
            assertTrue(("env" to "t") in store.entries)
        }
    }

    @Test fun aShellRemovalThatLeavesNoRowDropsThePersistedWindowButAnArchiveMoveKeepsIt() = runBlocking {
        val store = persistedThread("Removed reply")
        Fixture(store).use { f ->
            val shell = f.connect()
            f.shell(shell)
            // Opened in this process too, so memory holds it beside the disk.
            f.client.selectThread("t")
            f.threadSnapshot(withTimeout(30_000) { f.threads.receive() }, "Live reply")
            f.client.selectThread("u")
            // An archive move: the archived row arrives beside the active location's removal; the thread still exists.
            f.chunk(shell, """{"kind":"thread.updated","location":"archive","thread":{"id":"t","projectId":"p","title":"T","status":"idle","archivedAt":"2026-12-18T10:00:00Z"}},
                {"kind":"thread.removed","location":"active","threadId":"t"}""")
            delay(300)
            assertTrue(("env" to "t") in store.entries)
            // Removed from the archive too, with no row left anywhere: a delete, also on a slim shell that never retains.
            f.chunk(shell, """{"kind":"thread.removed","location":"archive","threadId":"t"}""")
            withTimeout(10_000) { while (("env" to "t") in store.entries) delay(10) }
            // The memory copy went too: reopening it repaints nothing.
            f.client.selectThread("t")
            assertTrue(f.client.state.value.messages.isEmpty())
        }
    }

    @Test fun forgettingTheMachineDropsItsPersistedThreads() = runBlocking {
        val store = persistedThread("Forgotten reply")
        Fixture(store).use { f ->
            f.cache.wipe("env")
            f.shell(f.connect())
            f.client.selectThread("t")
            assertTrue(f.client.state.value.messages.isEmpty())
        }
        assertTrue(store.entries.isEmpty())
    }

    @Test fun streamedDeltasAreNotWrittenOneByOne() = runBlocking {
        val store = MemoryThreadDiskStore()
        Fixture(store, quietMillis = 300).use { f ->
            f.shell(f.connect()); f.client.selectThread("t")
            val stream = withTimeout(30_000) { f.threads.receive() }
            // Every item is a new live projection of the open thread (as each frame of a streaming turn is).
            repeat(40) { i -> f.threadSnapshot(stream, "S" + "x".repeat(i)) }
            assertEquals("S" + "x".repeat(39), f.client.state.value.messages.single().text)
            withTimeout(10_000) { while (store.entries["env" to "t"]?.projection.toString().contains("S" + "x".repeat(39)).not()) delay(20) }
            delay(700)
            assertTrue("40 live projections wrote ${store.writes.get()} times", store.writes.get() <= 2)
        }
    }
}
