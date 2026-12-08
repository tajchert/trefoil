package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

class ProviderCommandCatalogsTest {
    // --- Pure cache rules ---

    private val basis = buildJsonObject { put("enabled", true); put("catalogDigest", "d1") }
    private fun catalog(pending: Boolean = false, name: String = "review") =
        ProviderCommandCatalog("claude", "/repo", listOf(ProviderSlashCommand(name)), emptyList(), pending)
    private fun snapshot(at: Long, pending: Boolean = false) = CommandCatalogSnapshot(catalog(pending), at)

    private fun ProviderCommandCatalogs.fetch(snapshot: CommandCatalogSnapshot?, fresh: Boolean = false, basis: JsonObject = this@ProviderCommandCatalogsTest.basis): ProviderCommandCatalog? {
        assertEquals(ProviderCommandCatalogs.Plan.Fetch, plan("claude", "/repo", basis, fresh))
        val request = CompletableDeferred<ProviderCommandCatalog?>()
        started("claude", "/repo", request)
        return finished("claude", "/repo", request, snapshot)
    }

    @Test fun freshForTtlFromCheckedAtOrArrivalThenRefetched() {
        var now = 1_000_000L
        val cache = ProviderCommandCatalogs { now }
        assertNull(cache.peek("claude", "/repo", basis))
        assertEquals(catalog(), cache.fetch(snapshot(now - 60_000)))
        now += COMMAND_CATALOG_TTL_MS - 1
        assertEquals(ProviderCommandCatalogs.Plan.Cached(catalog()), cache.plan("claude", "/repo", basis, false))
        now += 1
        assertEquals(ProviderCommandCatalogs.Plan.Fetch, cache.plan("claude", "/repo", basis, false))
    }

    @Test fun serverClockBehindDoesNotLoopRescans() {
        var now = 10 * COMMAND_CATALOG_TTL_MS
        val cache = ProviderCommandCatalogs { now }
        cache.fetch(snapshot(now - 2 * COMMAND_CATALOG_TTL_MS))
        assertTrue(cache.plan("claude", "/repo", basis, false) is ProviderCommandCatalogs.Plan.Cached)
        assertEquals(ProviderCommandCatalogs.Plan.Fetch, cache.plan("claude", "/repo", basis, fresh = true))
    }

    @Test fun pendingAndFailuresCoolDownAndStopAfterThreeAttempts() {
        var now = 1_000_000L
        val cache = ProviderCommandCatalogs { now }
        assertEquals(catalog(pending = true), cache.fetch(snapshot(now, pending = true)))
        assertEquals(ProviderCommandCatalogs.Plan.Hold(catalog(pending = true)), cache.plan("claude", "/repo", basis, false))
        now += COMMAND_CATALOG_RETRY_COOLDOWN_MS
        // A failure keeps what is held.
        assertEquals(catalog(pending = true), cache.fetch(null))
        now += COMMAND_CATALOG_RETRY_COOLDOWN_MS
        cache.fetch(null)
        // Out of attempts: no retry after the cooldown, only once the window ends.
        now += COMMAND_CATALOG_RETRY_COOLDOWN_MS
        assertEquals(ProviderCommandCatalogs.Plan.Hold(catalog(pending = true)), cache.plan("claude", "/repo", basis, false))
        now += COMMAND_CATALOG_TTL_MS
        assertEquals(catalog(), cache.fetch(snapshot(now)))
        assertTrue(cache.plan("claude", "/repo", basis, false) is ProviderCommandCatalogs.Plan.Cached)
    }

    @Test fun basisChangeDropsTheEntry() {
        val cache = ProviderCommandCatalogs { 1_000L }
        cache.fetch(snapshot(1_000L))
        val changed = buildJsonObject { put("enabled", true); put("catalogDigest", "d2") }
        assertNull(cache.peek("claude", "/repo", changed))
        assertEquals(ProviderCommandCatalogs.Plan.Fetch, cache.plan("claude", "/repo", changed, false))
        assertNull(cache.peek("claude", "/repo", basis))
    }

    @Test fun inFlightRequestIsJoinedAndAStaleOneIsIgnored() {
        val cache = ProviderCommandCatalogs { 1_000L }
        assertEquals(ProviderCommandCatalogs.Plan.Fetch, cache.plan("claude", "/repo", basis, false))
        val request = CompletableDeferred<ProviderCommandCatalog?>()
        cache.started("claude", "/repo", request)
        assertEquals(ProviderCommandCatalogs.Plan.Join(request), cache.plan("claude", "/repo", basis, false))
        assertEquals(ProviderCommandCatalogs.Plan.Join(request), cache.plan("claude", "/repo", basis, fresh = true))
        // The basis changed while it flew: its answer goes to its callers, not into the new entry.
        val changed = buildJsonObject { put("enabled", false) }
        assertEquals(ProviderCommandCatalogs.Plan.Fetch, cache.plan("claude", "/repo", changed, false))
        assertEquals(catalog(), cache.finished("claude", "/repo", request, snapshot(1_000L)))
        assertNull(cache.peek("claude", "/repo", changed))
    }

    @Test fun keepsAtMostThirtyTwoEntriesEvictingLeastRecentlyUsed() {
        val cache = ProviderCommandCatalogs { 1_000L }
        repeat(40) { index ->
            cache.plan("claude", "/repo/$index", basis, false)
            val request = CompletableDeferred<ProviderCommandCatalog?>()
            cache.started("claude", "/repo/$index", request)
            cache.finished("claude", "/repo/$index", request, CommandCatalogSnapshot(catalog().copy(cwd = "/repo/$index"), 1_000L))
            if (index > 0) cache.peek("claude", "/repo/0", basis)
        }
        assertEquals(COMMAND_CATALOG_MAX_ENTRIES, cache.size)
        assertNotNull(cache.peek("claude", "/repo/0", basis))
        assertNull(cache.peek("claude", "/repo/1", basis))
        cache.clear()
        assertEquals(0, cache.size)
    }

    @Test fun parsesLenientlyAndPicksTheMatchingSnapshot() {
        val reply = Json.parseToJsonElement("""{"providers":[
            {"instanceId":"other","workspaceSnapshots":[{"cwd":"/repo","checkedAt":"2026-01-01T00:00:00Z","slashCommands":[{"name":"wrong"}],"skills":[]}]},
            {"instanceId":"claude","models":[{"slug":"new"}],"workspaceSnapshots":[
                {"cwd":"/elsewhere","checkedAt":"2026-01-01T00:00:00Z","slashCommands":[{"name":"wrong"}],"skills":[]},
                {"cwd":"/repo","checkedAt":"2026-01-01T00:00:00.500Z","future":1,"slashCommandsPending":true,
                 "slashCommands":[{"name":" review ","description":"Review","input":{"hint":"branch"},"extra":true},{"description":"no name"},7,{"name":""}],
                 "skills":[{"name":"deploy","path":"/s","enabled":false,"displayName":"Deploy","shortDescription":"Ship","scope":"user","userInvocable":false},{"name":"bare"},{"path":"/x"}]}]}]}""")
        val parsed = commandCatalogSnapshot(reply, "claude", "/repo")!!
        assertEquals(Instant.parse("2026-01-01T00:00:00.500Z").toEpochMilli(), parsed.checkedAtMillis)
        assertEquals(ProviderCommandCatalog("claude", "/repo",
            listOf(ProviderSlashCommand("review", "Review", "branch")),
            listOf(ProviderSkill("deploy", "/s", enabled = false, displayName = "Deploy", shortDescription = "Ship", scope = "user", userInvocable = false), ProviderSkill("bare", "")),
            pending = true), parsed.catalog)
        assertNull(commandCatalogSnapshot(reply, "claude", "/missing"))
        assertNull(commandCatalogSnapshot(JsonPrimitive(1), "claude", "/repo"))
        val unreadableTime = Json.parseToJsonElement("""{"providers":[{"instanceId":"claude","workspaceSnapshots":[{"cwd":"/repo","checkedAt":"soon"}]}]}""")
        assertNull(commandCatalogSnapshot(unreadableTime, "claude", "/repo")!!.checkedAtMillis)
    }

    @Test fun basisUsesDigestOrListsAndRescanStamp() {
        val withDigest = Json.parseToJsonElement("""{"enabled":true,"catalogDigest":"d","slashCommands":[{"name":"a"}],"models":[],"workspaceRescannedAt":"t"}""").jsonObject
        assertEquals(Json.parseToJsonElement("""{"enabled":true,"catalogDigest":"d","workspaceRescannedAt":"t"}"""), commandCatalogBasis(withDigest))
        val withoutDigest = Json.parseToJsonElement("""{"enabled":true,"slashCommands":[{"name":"a"}],"skills":[]}""").jsonObject
        assertEquals(Json.parseToJsonElement("""{"enabled":true,"slashCommands":[{"name":"a"}],"skills":[]}"""), commandCatalogBasis(withoutDigest))
    }

    // --- T3Client over a fake socket ---

    @Test fun clientFetchesSharesCachesAndNeverTouchesModels() = runBlocking {
        Fixture().use { f ->
            f.connect()
            val models = f.client.state.value.models
            assertNull(f.client.peekProviderCommandCatalog("claude", "/repo"))
            val first = async { f.client.providerCommandCatalog("claude", "/repo") }
            val (payload, reply) = f.requests.receive()
            val second = async { f.client.providerCommandCatalog("claude", "/repo") }
            delay(100)
            reply(f.snapshotReply())
            val expected = ProviderCommandCatalog("claude", "/repo", listOf(ProviderSlashCommand("review", "Review a branch")), listOf(ProviderSkill("deploy", "/repo/.claude/skills/deploy", scope = "project")))
            assertEquals(expected, first.await())
            assertEquals(expected, second.await())
            assertEquals(1, f.refreshCount.get())
            assertEquals(Json.parseToJsonElement("""{"instanceId":"claude","cwd":"/repo","workspaceSnapshotsOnDemand":true,"providerCatalogsOnDemand":true}"""), payload)
            // Cached: no second request, and peek serves it.
            assertEquals(expected, f.client.providerCommandCatalog("claude", "/repo"))
            assertEquals(expected, f.client.peekProviderCommandCatalog("claude", "/repo"))
            assertEquals(1, f.refreshCount.get())
            // The reply's models never reach the catalog.
            assertEquals(models, f.client.state.value.models)
            assertEquals(listOf("m1"), models.map { it.model })
            // Past the TTL it is fetched again; `fresh` always is, and says so.
            f.now += COMMAND_CATALOG_TTL_MS
            val third = async { f.client.providerCommandCatalog("claude", "/repo") }
            f.requests.receive().second(f.snapshotReply())
            third.await()
            val forced = async { f.client.providerCommandCatalog("claude", "/repo", fresh = true) }
            val (forcedPayload, forcedReply) = f.requests.receive()
            assertEquals(true, forcedPayload["fresh"]?.jsonPrimitive?.boolean)
            forcedReply(f.snapshotReply())
            forced.await()
            assertEquals(3, f.refreshCount.get())
        }
    }

    @Test fun clientFailuresFallBackWithoutThrowingAndCoolDown() = runBlocking {
        Fixture().use { f ->
            f.connect()
            val fallback = ProviderCommandCatalog("claude", "/repo", listOf(ProviderSlashCommand("compact")), emptyList())
            // A timeout answers with the provider-level lists and leaves the connection alone.
            val timedOut = async { f.client.providerCommandCatalog("claude", "/repo") }
            f.requests.receive()
            assertEquals(fallback, timedOut.await())
            assertEquals(ConnectionStatus.Connected, f.client.state.value.connection)
            assertTrue(f.client.state.value.canWrite)
            // Cooling down: no request.
            assertEquals(fallback, f.client.providerCommandCatalog("claude", "/repo"))
            assertEquals(1, f.refreshCount.get())
            // A rejection after the cooldown also falls back.
            f.now += COMMAND_CATALOG_RETRY_COOLDOWN_MS
            val rejected = async { f.client.providerCommandCatalog("claude", "/repo") }
            f.requests.receive().second("REJECT")
            assertEquals(fallback, rejected.await())
            // A pending snapshot is returned as pending.
            f.now += COMMAND_CATALOG_RETRY_COOLDOWN_MS
            val pending = async { f.client.providerCommandCatalog("claude", "/repo") }
            f.requests.receive().second(f.snapshotReply(pending = true))
            assertTrue(pending.await()!!.pending)
            // Three attempts used: nothing more within the window.
            f.now += COMMAND_CATALOG_RETRY_COOLDOWN_MS
            assertTrue(f.client.providerCommandCatalog("claude", "/repo")!!.pending)
            assertEquals(3, f.refreshCount.get())
            // Unknown providers have no catalog.
            assertNull(f.client.providerCommandCatalog("nope", "/repo"))
        }
    }

    @Test fun providerBasisChangeInvalidatesAndDisconnectClears() = runBlocking {
        Fixture().use { f ->
            f.connect()
            val first = async { f.client.providerCommandCatalog("claude", "/repo") }
            f.requests.receive().second(f.snapshotReply())
            first.await()
            assertNotNull(f.client.peekProviderCommandCatalog("claude", "/repo"))
            // A rescan on the server changes the provider's digest: the snapshot no longer applies.
            f.pushProvider(digest = "d2")
            withTimeout(5_000) { while (f.client.peekProviderCommandCatalog("claude", "/repo") != null) delay(10) }
            val again = async { f.client.providerCommandCatalog("claude", "/repo") }
            f.requests.receive().second(f.snapshotReply())
            again.await()
            assertEquals(2, f.refreshCount.get())
            f.client.disconnect()
            assertNull(f.client.peekProviderCommandCatalog("claude", "/repo"))
            assertNull(f.client.providerCommandCatalog("claude", "/repo"))
            f.connect()
            assertNull(f.client.peekProviderCommandCatalog("claude", "/repo"))
        }
    }

    @Test fun withoutTheCapabilityProviderLevelListsAreUsed() = runBlocking {
        Fixture(snapshotsOnDemand = false).use { f ->
            f.connect()
            val expected = ProviderCommandCatalog("claude", "/repo", listOf(ProviderSlashCommand("compact")), emptyList())
            assertEquals(expected, f.client.peekProviderCommandCatalog("claude", "/repo"))
            assertEquals(expected, f.client.providerCommandCatalog("claude", "/repo"))
            assertEquals(0, f.refreshCount.get())
        }
    }

    private class Fixture(snapshotsOnDemand: Boolean = true) : AutoCloseable {
        val server = MockWebServer()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        @Volatile var now = 1_000_000L
        val client = T3Client(scope, requestTimeoutMillis = 150, usageClockMillis = { now }, providerCatalogTimeoutMillis = 300)
        val refreshCount = AtomicInteger()
        /** Each `server.refreshProviders` payload with a reply function ("REJECT" fails it; never calling it times out). */
        val requests = Channel<Pair<JsonObject, (String) -> Unit>>(Channel.UNLIMITED)
        @Volatile private var configStream: Pair<WebSocket, String>? = null
        private fun provider(digest: String) = """{"instanceId":"claude","driver":"claudeAgent","enabled":true,"models":[{"slug":"m1","name":"M1"}],"slashCommands":[{"name":"compact"}],"skills":[],"catalogDigest":"$digest"}"""
        private val configBody = """{"environment":{"capabilities":{"providerWorkspaceSnapshotsOnDemand":$snapshotsOnDemand}},"providers":[${provider("d1")}]}"""

        fun snapshotReply(pending: Boolean = false): String = """{"providers":[{"instanceId":"claude","driver":"claudeAgent","enabled":true,
            "models":[{"slug":"other","name":"Other"}],"workspaceSnapshots":[{"cwd":"/repo","checkedAt":"${Instant.ofEpochMilli(now)}",
            "slashCommands":[{"name":"review","description":"Review a branch"}],${if (pending) "\"slashCommandsPending\":true," else ""}
            "skills":[{"name":"deploy","path":"/repo/.claude/skills/deploy","scope":"project","enabled":true}]}]}]}"""

        fun pushProvider(digest: String) {
            val (socket, id) = configStream!!
            socket.send("""{"_tag":"Chunk","requestId":"$id","values":[{"version":1,"type":"providerStatuses","payload":{"providers":[${provider(digest)}]}}]}""")
        }

        init {
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when {
                    request.path == "/.well-known/t3/environment" -> json("""{"environmentId":"fixture","orchestrationProtocolVersion":2}""")
                    request.path == "/api/auth/session" -> json("""{"authenticated":true,"scopes":["orchestration:operate"]}""")
                    request.path.orEmpty().startsWith("/api/auth/websocket-ticket") -> json("""{"ticket":"fixture"}""")
                    request.path.orEmpty().startsWith("/ws?") -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val frame = EffectRpc.decode(text).single()
                            if (frame.string("_tag") != "Request") return
                            val id = frame.string("id")
                            when (frame.string("tag")) {
                                "server.getConfig" -> success(webSocket, id, configBody)
                                "subscribeServerConfig" -> { configStream = webSocket to id; webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[{"version":1,"type":"snapshot","config":$configBody}]}""") }
                                "orchestration.subscribeShell" -> webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[{"kind":"snapshot","snapshot":{"projects":[],"threads":[]}},{"kind":"synchronized"}]}""")
                                "server.refreshProviders" -> {
                                    refreshCount.incrementAndGet()
                                    requests.trySend(frame.obj("payload") to { body ->
                                        if (body == "REJECT") webSocket.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Failure","cause":[{"_tag":"Fail","error":{}}]}}""")
                                        else success(webSocket, id, body)
                                    })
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
            client.connect(SavedEnvironment("fixture", "Fixture", server.url("/").toString(), "fixture-token"))
            withTimeout(5_000) { client.state.first { it.canWrite } }
        }
        fun success(socket: WebSocket, id: String, value: String) { socket.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Success","value":$value}}""") }
        private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
        override fun close() { client.close(); scope.cancel(); server.shutdown() }
    }
}
