package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** Server self-update: maintenance facts, release checks (npm and GitHub), the send-once update and lifecycle `ready`. */
class ServerUpdateSessionTest {
    private fun json(value: String) = Json.parseToJsonElement(value).jsonObject
    private fun fixture(name: String): String {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "protocol/fixtures/$name").isFile) dir = dir.parentFile
        return File(dir ?: error("Fixture $name not found"), "protocol/fixtures/$name").readText()
    }

    @Test fun maintenanceFactsComeFromTheConfigAndSession() {
        val config = json(fixture("server-config-self-update.json"))
        val session = json("""{"authenticated":true,"permissions":["orchestration:operate","environment:maintain"]}""")
        val facts = parseServerMaintenance("env-1", config, session)!!
        assertEquals("0.37.0", facts.serverVersion)
        assertEquals(ServerSelfUpdateKind.BootService, facts.selfUpdate)
        assertTrue(facts.progress); assertTrue(facts.npmReleaseLookup); assertFalse(facts.desktopAppUpdate)
        assertEquals(ServerInstallation("t3-launcher", launcher = "/home/dev/.t3/bin/t3", baseDir = "/home/dev/.t3"), facts.installation)
        assertNull("Updates in auto mode stay with the user", facts.updatesManagedBy)
        assertTrue(facts.canSelfUpdate)

        val off = json(fixture("server-config-self-update.json").replace("\"mode\": \"auto\"", "\"mode\": \"off\""))
        assertEquals("Acme", parseServerMaintenance("env-1", off, session)!!.updatesManagedBy)
        assertNull("No server version, no facts", parseServerMaintenance("env-1", json("""{"environment":{"capabilities":{}}}"""), session))
        val bare = parseServerMaintenance("env-1", json("""{"environment":{"serverVersion":"0.37.0","capabilities":{"serverInstallation":{"kind":"future"}}}}"""), session)!!
        assertNull(bare.selfUpdate); assertNull(bare.installation); assertFalse(bare.canSelfUpdate)
    }

    @Test fun refusedUpdatesAreReadPerTargetVersion() {
        val session = json("""{"authenticated":true}""")
        fun refused(list: String) = parseServerMaintenance("env-1", json("""{"environment":{"serverVersion":"0.37.0"},"refusedUpdates":$list}"""), session)!!.refusedUpdates
        assertEquals(mapOf("0.38.0" to "old launcher"), refused("""[{"targetVersion":"0.38.0","reason":"old launcher"},{"targetVersion":"0.38.0","reason":"later"},{"targetVersion":"0.39.0"},7]"""))
        assertTrue(refused("""null""").isEmpty())
        assertTrue("An older server says nothing", parseServerMaintenance("env-1", json("""{"environment":{"serverVersion":"0.37.0"}}"""), session)!!.refusedUpdates.isEmpty())
    }

    @Test fun environmentMaintainFollowsT3SessionGrants() {
        assertTrue(grantsEnvironmentMaintain(json("""{"authenticated":true,"permissions":["environment:maintain"]}""")))
        assertFalse("Explicit permissions decide alone", grantsEnvironmentMaintain(json("""{"authenticated":true,"permissions":["orchestration:operate"],"scopes":["environment:maintain"]}""")))
        assertTrue(grantsEnvironmentMaintain(json("""{"authenticated":true,"scopes":["environment:maintain"]}""")))
        assertTrue("Old servers authorize updates with operate", grantsEnvironmentMaintain(json("""{"authenticated":true,"scopes":["orchestration:operate"],"auth":{"policy":"x"}}""")))
        assertFalse("A server with serverUpdateScope wants the scope itself",
            grantsEnvironmentMaintain(json("""{"authenticated":true,"scopes":["orchestration:operate"],"auth":{"serverUpdateScope":"environment:maintain"}}""")))
        assertFalse(grantsEnvironmentMaintain(json("""{"authenticated":false,"permissions":["environment:maintain"]}""")))
        assertFalse("A session that does not say it is authenticated grants nothing", grantsEnvironmentMaintain(json("""{"permissions":["environment:maintain"]}""")))
    }

    @Test fun wireShapesMatchTheFixtures() {
        val progress = json(fixture("server-update-progress.json"))
        assertEquals(progress.obj("request").obj("payload"), serverUpdatePayload("0.38.0", 41))
        assertEquals(json("""{"targetVersion":"0.38.0"}"""), serverUpdatePayload("0.38.0", null))
        val events = progress["chunks"]!!.jsonArray.map { serverUpdateEvent(it.jsonObject) }
        assertEquals(listOf(ServerUpdateEvent.Progress(ServerUpdateStage.Downloading), ServerUpdateEvent.Progress(ServerUpdateStage.Installing),
            ServerUpdateEvent.Complete(ServerUpdateAccepted("0.38.0", "boot-service", "upd-1"))), events)
        assertNull(serverUpdateEvent(json("""{"type":"progress","stage":"verifying"}""")))
        assertEquals("The service launcher is not running.", serverUpdateRefusal(exitFailError(progress.obj("refusal"))))
        assertEquals("No", serverUpdateRefusal(json("""{"_tag":"EnvironmentAuthorizationError","message":"No","requiredScope":"environment:maintain"}""")))
        assertNull(serverUpdateRefusal(json("""{"_tag":"SomethingNew","reason":"x"}""")))

        val npm = json(fixture("server-npm-release.json"))
        assertEquals(npm.obj("request").obj("payload"), npmReleasePayload(npmReleaseSpec("stable")!!))
        assertEquals("nightly", npmReleaseSpec("nightly")); assertNull(npmReleaseSpec("preview"))
        assertEquals(NpmRelease("0.38.0", 41), npmRelease(npm["value"]))
        assertNull(npmRelease(npm["notFound"]))

        val ready = serverLifecycleReady(json(fixture("server-lifecycle-ready.json")))!!
        assertEquals(ServerLifecycleReady("2026-12-18T18:00:00.000Z", "0.38.0", ServerUpdateOutcome("upd-1", "0.37.0", "0.38.0", "committed", null)), ready)
        assertNull(serverLifecycleReady(json("""{"version":1,"sequence":1,"type":"welcome","payload":{}}""")))

        assertEquals(listOf("v0.38.0-nightly.20261218.2", "v0.38.0-nightly.20261218.1", "v0.37.0"), atomReleaseTags(fixture("github-releases.atom")))
        assertEquals("0.38.0-nightly.20261218.2", newestReleaseVersion(atomReleaseTags(fixture("github-releases.atom")).map { it to false }, "nightly"))
        assertNull(newestReleaseVersion(listOf("v0.39.0-preview.20261218.1" to true), "preview"))
    }

    @Test fun onlyANewerReleaseOnTheSameTrackIsOffered() {
        assertEquals(ServerReleaseCheck("0.37.0", "0.38.0", 41), releaseOffer("0.37.0", "0.38.0", 41))
        assertEquals(ServerReleaseCheck("0.37.0", null), releaseOffer("0.37.0", "0.37.0", 40))
        assertEquals(ServerReleaseCheck("0.38.0", null), releaseOffer("0.38.0", "0.37.0"))
        assertEquals("Nightly is never offered to Stable", ServerReleaseCheck("0.37.0", null), releaseOffer("0.37.0", "0.38.0-nightly.20261218.1"))
        assertEquals(ServerReleaseCheck("0.37.0", null), releaseOffer("0.37.0", "latest"))
        assertEquals(ServerReleaseCheck("0.37.0", null), releaseOffer("0.37.0", null))
    }

    private class Fixture(
        val capabilities: String = """"serverSelfUpdate":"boot-service","serverSelfUpdateProgress":true,"npmReleaseLookup":true""",
        permissions: String = """"orchestration:read","orchestration:operate","environment:maintain"""",
        serverVersion: String = "0.37.0",
        policy: String = "",
        requestTimeoutMillis: Long = 30_000,
        serverUpdateTimeoutMillis: Long = 30_000,
    ) : AutoCloseable {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val server = MockWebServer()
        val client: T3Client
        val calls = CopyOnWriteArrayList<Pair<String, JsonObject>>()
        val githubRequests = CopyOnWriteArrayList<RecordedRequest>()
        /** Request ids of update requests, and every Interrupt the client sent. */
        val updateIds = CopyOnWriteArrayList<String>()
        val interrupts = CopyOnWriteArrayList<String>()
        fun updateInterrupted() = interrupts.any { it in updateIds }
        @Volatile var socket: WebSocket? = null
        /** Answers one update request; it may send chunks, an Exit, or drop the socket. */
        @Volatile var onUpdate: (WebSocket, String) -> Unit = { ws, id ->
            chunk(ws, id, """{"type":"progress","stage":"downloading"}""")
            chunk(ws, id, """{"type":"progress","stage":"installing"}""")
            chunk(ws, id, """{"type":"complete","result":{"targetVersion":"0.38.0","method":"boot-service","updateId":"upd-1"}}""")
            ws.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Success","value":null}}""")
        }
        @Volatile var npmReply: String = """{"version":"0.38.0","databaseMigration":41}"""
        @Volatile var github: (RecordedRequest) -> MockResponse = { MockResponse().setResponseCode(404) }
        @Volatile var lifecycle: String = """{"version":1,"sequence":3,"type":"ready","payload":{"at":"2026-12-18T18:00:00.000Z","environment":{"environmentId":"env","serverVersion":"0.38.0","capabilities":{}},"updateOutcome":{"id":"upd-1","fromVersion":"0.37.0","targetVersion":"0.38.0","status":"committed"}}}"""
        init {
            val config = """{"providers":[],"environment":{"environmentId":"env","serverVersion":"$serverVersion","capabilities":{$capabilities}}$policy,"settings":{}}"""
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when {
                    request.path.orEmpty().startsWith("/pingdotgg/") -> { githubRequests += request; github(request) }
                    request.path == "/.well-known/t3/environment" -> json("""{"environmentId":"env","orchestrationProtocolVersion":2}""")
                    request.path == "/api/auth/session" -> json("""{"authenticated":true,"permissions":[$permissions]}""")
                    request.path == "/api/auth/websocket-ticket/rpc" -> json("""{"ticket":"rpc"}""")
                    request.path.orEmpty().startsWith("/ws?") -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) { socket = webSocket }
                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val frame = EffectRpc.decode(text).single()
                            if (frame.string("_tag") == "Ping") { webSocket.send("""{"_tag":"Pong"}"""); return }
                            if (frame.string("_tag") == "Interrupt") { interrupts += frame.string("requestId"); return }
                            if (frame.string("_tag") != "Request") return
                            val id = frame.string("id")
                            when (val tag = frame.string("tag")) {
                                "server.getConfig" -> complete(webSocket, id, config)
                                "subscribeServerConfig" -> chunk(webSocket, id, """{"version":1,"type":"snapshot","config":$config}""")
                                "orchestration.subscribeShell" -> chunk(webSocket, id, """{"kind":"snapshot","snapshot":{"snapshotSequence":10,"projects":[],"threads":[]}},{"kind":"synchronized"}""")
                                "server.getNpmRelease" -> { calls += tag to frame.obj("payload"); complete(webSocket, id, npmReply) }
                                "subscribeServerLifecycle" -> { calls += tag to frame.obj("payload"); chunk(webSocket, id, """{"version":1,"sequence":1,"type":"welcome","payload":{}}"""); chunk(webSocket, id, lifecycle) }
                                "server.updateServerWithProgress", "server.updateServer" -> { calls += tag to frame.obj("payload"); updateIds += id; onUpdate(webSocket, id) }
                            }
                        }
                    })
                    else -> MockResponse().setResponseCode(404)
                }
            }
            server.start()
            client = T3Client(scope, requestTimeoutMillis = requestTimeoutMillis, serverUpdateTimeoutMillis = serverUpdateTimeoutMillis,
                releaseUrls = ServerReleaseUrls(server.url("/pingdotgg/t3code/releases"), server.url("/pingdotgg/api/releases")))
        }
        suspend fun connect() {
            client.connect(SavedEnvironment("env", "Fixture", server.url("/").toString(), "bearer-secret"))
            withTimeout(30_000) { client.state.first { it.shellLive } }
            withTimeout(30_000) { client.serverMaintenance.first { it != null } }
        }
        fun calls(tag: String) = calls.filter { it.first == tag }.map { it.second }
        override fun close() { client.close(); scope.cancel(); server.shutdown() }
        companion object {
            fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
            fun complete(ws: WebSocket, id: String, value: String) { ws.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Success","value":$value}}""") }
            fun chunk(ws: WebSocket, id: String, value: String) { ws.send("""{"_tag":"Chunk","requestId":"$id","values":[$value]}""") }
            fun fail(ws: WebSocket, id: String, error: String) { ws.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Failure","cause":[{"_tag":"Fail","error":$error}]}}""") }
        }
    }

    private suspend fun Fixture.update(onStage: (ServerUpdateStage) -> Unit = {}) = client.updateServer("env", "0.38.0", 41, onStage)

    @Test fun maintenanceIsPublishedWhileConnectedAndClearedOnDisconnect() = runBlocking<Unit> {
        Fixture().use { f ->
            assertNull(f.client.serverMaintenance.value)
            f.connect()
            val facts = f.client.serverMaintenance.value!!
            assertEquals("env", facts.environmentId)
            assertTrue(facts.canSelfUpdate)
            f.client.disconnect()
            assertNull(f.client.serverMaintenance.value)
        }
    }

    @Test fun progressStagesThenCompleteAreAcceptedAndSentOnce() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            val stages = CopyOnWriteArrayList<ServerUpdateStage>()
            assertEquals(ServerUpdateAccepted("0.38.0", "boot-service", "upd-1"), f.update { stages += it })
            assertEquals(listOf(ServerUpdateStage.Downloading, ServerUpdateStage.Installing), stages)
            assertEquals(listOf(json("""{"targetVersion":"0.38.0","targetDatabaseMigration":41}""")), f.calls("server.updateServerWithProgress"))
            assertTrue(f.calls("server.updateServer").isEmpty())
            assertEquals(ConnectionStatus.Connected, f.client.state.value.connection)
        }
    }

    @Test fun socketLossAfterProgressIsAnAcceptedHandoff() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            f.onUpdate = { ws, id -> Fixture.chunk(ws, id, """{"type":"progress","stage":"downloading"}"""); Thread.sleep(100); ws.cancel() }
            assertEquals(ServerUpdateAccepted("0.38.0", "boot-service", null), f.update())
            assertEquals(1, f.calls("server.updateServerWithProgress").size)
            assertNull("The lost connection's facts are gone", f.client.serverMaintenance.value)
        }
    }

    @Test fun socketLossBeforeAnyProgressIsUnknownAndNeverResent() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            f.onUpdate = { ws, _ -> ws.cancel() }
            val error = runCatching { f.update() }.exceptionOrNull()
            assertTrue("$error", error is UncertainOutcomeException)
            // Reconnecting never replays the update.
            f.connect()
            delay(200)
            assertEquals(1, f.calls("server.updateServerWithProgress").size)
        }
    }

    @Test fun aRefusalCarriesTheReasonAndKeepsTheSession() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            f.onUpdate = { ws, id -> Fixture.fail(ws, id, """{"_tag":"ServerSelfUpdateError","reason":"The service launcher is not running."}""") }
            val error = runCatching { f.update() }.exceptionOrNull()
            assertTrue("$error", error is ServerUpdateException)
            assertEquals("The service launcher is not running.", error?.message)
            assertEquals(ConnectionStatus.Connected, f.client.state.value.connection)
            assertNotNull(f.client.serverMaintenance.value)
        }
    }

    @Test fun aStreamThatEndsWithoutCompleteIsAFailure() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            f.onUpdate = { ws, id -> Fixture.chunk(ws, id, """{"type":"progress","stage":"downloading"}"""); Fixture.complete(ws, id, "null") }
            val error = runCatching { f.update() }.exceptionOrNull()
            assertTrue("$error", error is ServerUpdateException)
        }
    }

    @Test fun aSilentUpdateTimesOutWithoutInterruptingTheInstall() = runBlocking<Unit> {
        Fixture(serverUpdateTimeoutMillis = 500).use { f ->
            f.connect()
            f.onUpdate = { ws, id -> Fixture.chunk(ws, id, """{"type":"progress","stage":"downloading"}""") }
            assertTrue(runCatching { f.update() }.exceptionOrNull() is UncertainOutcomeException)
            delay(200)
            assertTrue("The update request is never interrupted", !f.updateInterrupted())
            assertEquals(ConnectionStatus.Connected, f.client.state.value.connection)
        }
        Fixture(capabilities = """"serverSelfUpdate":"respawn"""", serverUpdateTimeoutMillis = 500).use { f ->
            f.connect()
            f.onUpdate = { _, _ -> }
            assertTrue(runCatching { f.update() }.exceptionOrNull() is UncertainOutcomeException)
            delay(200)
            assertTrue("The unary update request is never interrupted", !f.updateInterrupted())
        }
        Fixture().use { f ->
            f.connect()
            f.onUpdate = { _, _ -> }
            val job = launch(Dispatchers.Default) { runCatching { f.update() } }
            withTimeout(10_000) { while (f.calls("server.updateServerWithProgress").isEmpty()) delay(20) }
            job.cancelAndJoin()
            delay(200)
            assertTrue("Leaving the screen never interrupts the update", !f.updateInterrupted())
        }
    }

    @Test fun unaryUpdateOnOlderServers() = runBlocking<Unit> {
        Fixture(capabilities = """"serverSelfUpdate":"respawn"""").use { f ->
            f.connect()
            f.onUpdate = { ws, id -> Fixture.complete(ws, id, """{"targetVersion":"0.38.0","method":"respawn"}""") }
            val stages = CopyOnWriteArrayList<ServerUpdateStage>()
            assertEquals(ServerUpdateAccepted("0.38.0", "respawn", null), f.update { stages += it })
            assertTrue(stages.isEmpty())
            assertEquals(1, f.calls("server.updateServer").size)
            assertTrue(f.calls("server.updateServerWithProgress").isEmpty())
        }
        Fixture(capabilities = """"serverSelfUpdate":"boot-service"""").use { f ->
            f.connect()
            f.onUpdate = { ws, _ -> ws.cancel() }
            assertEquals("A unary request lost with the socket on a service host is a handoff",
                ServerUpdateAccepted("0.38.0", "boot-service", null), f.update())
        }
    }

    @Test fun nothingIsSentWithoutSelfUpdateMaintainOrWhenManagedOrDisconnected() = runBlocking<Unit> {
        val cases = listOf(
            Fixture(capabilities = """"serverSelfUpdate":"desktop-managed","desktopAppUpdate":true"""),
            Fixture(capabilities = ""),
            Fixture(permissions = """"orchestration:read","orchestration:operate""""),
            Fixture(policy = ""","managedPolicy":{"organization":"Acme","lockedSettings":[],"limits":{"updates":{"mode":"off"}}}"""),
        )
        for (f in cases) f.use {
            f.connect()
            val error = runCatching { f.update() }.exceptionOrNull()
            assertTrue("$error", error is ServerUpdateException)
            assertTrue(f.calls.isEmpty())
        }
        Fixture(policy = ""","managedPolicy":{"organization":"Acme","lockedSettings":[],"limits":{"updates":{"mode":"off"}}}""").use { f ->
            f.connect()
            assertEquals("Acme manages T3 Code updates.", runCatching { f.update() }.exceptionOrNull()?.message)
            assertEquals("Acme manages T3 Code updates.", runCatching { f.client.checkServerRelease("env") }.exceptionOrNull()?.message)
        }
        Fixture().use { f ->
            f.connect()
            assertTrue("Another machine", runCatching { f.client.updateServer("other", "0.38.0") }.exceptionOrNull() is ServerUpdateException)
            assertTrue("A dist-tag", runCatching { f.client.updateServer("env", "latest") }.exceptionOrNull() is ServerUpdateException)
            assertTrue("A track switch", runCatching { f.client.updateServer("env", "0.38.0-nightly.20261218.1") }.exceptionOrNull() is ServerUpdateException)
            f.client.disconnect()
            assertTrue("Disconnected", runCatching { f.update() }.exceptionOrNull() is ServerUpdateException)
            assertTrue(f.calls.isEmpty())
        }
    }

    @Test fun releaseChecksUseTheServerRegistryWhenItCan() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            assertEquals(ServerReleaseCheck("0.37.0", "0.38.0", 41), f.client.checkServerRelease("env"))
            assertEquals(listOf(json("""{"spec":"latest"}""")), f.calls("server.getNpmRelease"))
            f.npmReply = "null"
            assertEquals(ServerReleaseCheck("0.37.0", null), f.client.checkServerRelease("env"))
            assertTrue(f.githubRequests.isEmpty())
        }
    }

    @Test fun releaseChecksFallBackToGitHub() = runBlocking<Unit> {
        Fixture(capabilities = """"serverSelfUpdate":"boot-service"""").use { f ->
            f.github = { request ->
                if (request.path == "/pingdotgg/t3code/releases/latest") Fixture.json(fixture("github-release-latest.json")) else MockResponse().setResponseCode(404)
            }
            f.connect()
            assertEquals(ServerReleaseCheck("0.37.0", "0.38.0"), f.client.checkServerRelease("env"))
            assertTrue(f.calls("server.getNpmRelease").isEmpty())
            val request = f.githubRequests.single()
            assertEquals("application/json", request.getHeader("Accept"))
            assertNull("No credentials go to GitHub", request.getHeader("Authorization"))
        }
        Fixture(capabilities = """"serverSelfUpdate":"boot-service"""", serverVersion = "0.38.0-nightly.20261217.1").use { f ->
            f.github = { request ->
                if (request.path == "/pingdotgg/t3code/releases.atom") MockResponse().setBody(fixture("github-releases.atom")) else MockResponse().setResponseCode(404)
            }
            f.connect()
            assertEquals(ServerReleaseCheck("0.38.0-nightly.20261217.1", "0.38.0-nightly.20261218.2"), f.client.checkServerRelease("env"))
        }
        Fixture(capabilities = "", serverVersion = "0.39.0-preview.20261210.1").use { f ->
            // The feed lists no preview; the paged API does.
            f.github = { request ->
                when {
                    request.path == "/pingdotgg/t3code/releases.atom" -> MockResponse().setBody(fixture("github-releases.atom"))
                    request.path.orEmpty().startsWith("/pingdotgg/api/releases?") -> Fixture.json("""[{"tag_name":"v0.39.0-preview.20261218.1","draft":true},{"tag_name":"v0.39.0-preview.20261215.1"},{"tag_name":"v0.38.0"}]""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
            f.connect()
            assertEquals("The draft is skipped", ServerReleaseCheck("0.39.0-preview.20261210.1", "0.39.0-preview.20261215.1"), f.client.checkServerRelease("env"))
            assertEquals("/pingdotgg/api/releases?per_page=100&page=1", f.githubRequests.last().path)
        }
        Fixture(capabilities = "").use { f ->
            f.github = { MockResponse().setResponseCode(503) }
            f.connect()
            val error = runCatching { f.client.checkServerRelease("env") }.exceptionOrNull()
            assertTrue("$error", error is ServerUpdateException)
            assertEquals("Could not check releases (503). Try again.", error?.message)
        }
    }

    @Test fun lifecycleReadyIsTheFirstReadyEvent() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            val ready = f.client.serverLifecycleReady("env", 10_000)
            assertEquals("0.38.0", ready.serverVersion)
            assertEquals(ServerUpdateOutcome("upd-1", "0.37.0", "0.38.0", "committed", null), ready.outcome)
            assertEquals(listOf(JsonObject(emptyMap())), f.calls("subscribeServerLifecycle"))
            assertEquals(ConnectionStatus.Connected, f.client.state.value.connection)
            f.lifecycle = """{"version":1,"sequence":4,"type":"legacyThreadMigration","payload":{"status":"running","totalThreadCount":1}}"""
            assertTrue(runCatching { f.client.serverLifecycleReady("env", 500) }.exceptionOrNull() is ServerUpdateException)
            assertEquals("A timed-out wait never fails the session", ConnectionStatus.Connected, f.client.state.value.connection)
            assertTrue(runCatching { f.client.serverLifecycleReady("other", 500) }.exceptionOrNull() is ServerUpdateException)
        }
    }
}
