package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import okhttp3.WebSocket
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/** A shell resumed on the descriptor's word, alongside the config that has to confirm it. */
class UnverifiedShellTest {
    @get:Rule val timeout: Timeout = Timeout.seconds(120)
    private fun item(text: String) = Json.parseToJsonElement(text).jsonObject
    private val origin = ShellOrigin("env", "1.2.3", 40)

    @Test fun theDescriptorNamesAnOriginOnlyWhenItSaysHowCompleteItsShellIs() {
        fun read(descriptor: String, slim: Boolean = false) = descriptorShellOrigin("env", item(descriptor), slim)
        assertEquals(origin, read(ConnectHost.describe()))
        assertEquals(origin.copy(slim = true), read(ConnectHost.describe(), slim = true))
        assertEquals("Named, if only to refuse", origin, read(ConnectHost.describe(capabilities = """{"shellThreadFamilies":false}""")))
        assertNull(read(ConnectHost.describe(capabilities = "{}")))
        assertNull(read(ConnectHost.describe(version = null)))
        assertNull(read("""{"environmentId":"env","serverVersion":"1.2.3"}"""))
        assertNull(descriptorShellOrigin("other", item(ConnectHost.describe()), slim = false))
    }

    @Test fun heldItemsStartOverAtASnapshotAndNeverGrowWithoutBound() {
        val held = UnverifiedShell("1", origin, maxItems = 3)
        held.add(listOf(item(ConnectHost.updated(11, "a")), item(ConnectHost.snapshot(20)), item(ConnectHost.updated(21, "a"))))
        assertEquals(listOf("snapshot", "thread.updated"), held.items.map { it.string("kind") })
        held.add(listOf(item("""{"kind":"snapshot","resolvedRepositoryIdentityRoots":[],"snapshot":{}}""")))
        assertEquals("Project enrichment replaces nothing", 3, held.items.size)
        held.add(listOf(item(ConnectHost.updated(22, "a"))))
        assertFalse(held.usable); assertTrue(held.items.isEmpty())
        held.add(listOf(item(ConnectHost.updated(23, "a"))))
        assertTrue("A gap is never filled from its middle", held.items.isEmpty())
        held.add(listOf(item(ConnectHost.snapshot(30)), item(ConnectHost.updated(31, "a"))))
        assertTrue(held.usable); assertEquals(2, held.items.size)
    }

    private class Session(val host: ConnectHost, val client: T3Client, private val scope: CoroutineScope) {
        val state get() = client.state.value
        fun titles() = state.threads.associate { it.id to it.title }
        fun assertUntouched() {
            assertEquals(mapOf("a" to "a", "b" to "b"), titles())
            assertFalse(state.canWrite || state.canWriteThreads || state.shellLive || state.canRead)
        }
        fun connecting(): Deferred<Unit> = scope.async { client.connect(host.environment()) }
        suspend fun live() = withTimeout(30_000) { client.state.first { it.canWrite } }
        /** The resume sent while the config was held. */
        suspend fun held(): Pair<ConnectHost.Shell, Pair<WebSocket, String>> {
            val shell = host.nextShell()
            assertEquals(0, host.count("CONFIG answered"))
            return shell to host.nextConfig()
        }
    }

    /** Runs [test] on a client that holds rows `a` and `b` with a cursor at 10, disconnected, against a host holding its config. */
    private fun withCursor(seededBy: String? = null, test: suspend CoroutineScope.(Session) -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        ConnectHost().use { host ->
            val client = T3Client(scope)
            try {
                host.configEnvironment = seededBy
                client.connect(host.environment())
                host.chunk(host.nextShell(), "${ConnectHost.snapshot(10, ConnectHost.thread("a"), ConnectHost.thread("b"))}, ${ConnectHost.SYNCHRONIZED}")
                client.disconnect(); host.configEnvironment = null
                host.events.clear(); host.holdConfig = true
                test(Session(host, client, scope))
            } finally { client.close(); scope.cancel() }
        }
    }

    @Test fun aResumeGoesOutWithTheConfigAndShowsOnlyOnceTheConfigConfirmsIt() = withCursor { s ->
        val connecting = s.connecting()
        val (shell, config) = s.held()
        assertEquals(10L, shell.afterSequence)
        assertEquals(JsonPrimitive(true), shell.input["httpSnapshotFallback"])
        // Both chunks are acknowledged, so the server never stalls on them.
        s.host.chunk(shell, ConnectHost.updated(11, "a", "A1"))
        s.host.chunk(shell, """${ConnectHost.updated(12, "a", "A2")}, {"kind":"thread.removed","sequence":13,"location":"active","threadId":"b"}, ${ConnectHost.SYNCHRONIZED}""")
        s.assertUntouched()
        assertEquals(ConnectionStatus.Connecting, s.state.connection)
        s.host.answerConfig(config)
        connecting.await()
        s.live()
        assertEquals(mapOf("a" to "A2"), s.titles())
        assertEquals("One shell stream", 1, s.host.count("SUB shell"))
        s.host.chunk(shell, ConnectHost.updated(14, "a", "A3"))
        assertEquals("Live from here on", mapOf("a" to "A3"), s.titles())
        val cursor = s.client.shellCacheEntry("env")!!.cursor!!
        assertEquals(14L, cursor.sequence)
        assertEquals("1.2.3" to 40L, cursor.serverVersion to cursor.databaseMigration)
    }

    @Test fun aMarkerAfterTheConfigEndsTheResumeAsBefore() = withCursor { s ->
        val connecting = s.connecting()
        val (shell, config) = s.held()
        s.host.chunk(shell, ConnectHost.updated(11, "a", "A1"))
        s.host.answerConfig(config)
        connecting.await()
        assertEquals("A1", s.titles()["a"])
        assertFalse(s.state.canWrite)
        s.host.chunk(shell, ConnectHost.SYNCHRONIZED)
        assertTrue(s.state.canWrite)
    }

    @Test fun aConfigFromAnotherServerStateLoadsOneFullSnapshot() {
        for (environment in listOf(ConnectHost.describe(version = "1.2.4"), ConnectHost.describe(migration = 41), ConnectHost.describe(version = null))) withCursor { s ->
            s.host.configEnvironment = environment
            val connecting = s.connecting()
            val (stale, config) = s.held()
            s.host.chunk(stale, """${ConnectHost.updated(11, "a", "Stale")}, ${ConnectHost.SYNCHRONIZED}""")
            s.host.answerConfig(config)
            connecting.await()
            val full = s.host.nextShell()
            assertNull(full.afterSequence)
            assertEquals(stale.id, withTimeout(30_000) { s.host.interrupts.receive() })
            s.assertUntouched()
            // A late frame of the dropped stream changes nothing.
            stale.socket.send("""{"_tag":"Chunk","requestId":"${stale.id}","values":[${ConnectHost.updated(12, "a", "Stale")}, ${ConnectHost.SYNCHRONIZED}]}""")
            s.host.chunk(full, ConnectHost.snapshot(5, ConnectHost.thread("c")))
            assertEquals(mapOf("c" to "c"), s.titles())
            assertFalse(s.state.canWrite)
            s.host.chunk(full, ConnectHost.SYNCHRONIZED)
            assertTrue(s.state.canWrite)
            assertEquals(2, s.host.count("SUB shell"))
            val reported = item(environment)["serverVersion"]?.jsonPrimitive?.content
            assertEquals("The next cursor belongs to the config's server", reported, s.client.shellCacheEntry("env")!!.cursor?.serverVersion)
        }
    }

    @Test fun aDescriptorThatRulesTheCursorOutLoadsASnapshotWithTheConfig() {
        val slim = ConnectHost.describe(capabilities = """{"shellThreadFamilies":true,"shellOlderSettled":true}""")
        for (descriptor in listOf(ConnectHost.describe(version = "1.2.4"), ConnectHost.describe(migration = 41), slim)) withCursor { s ->
            s.host.descriptor = descriptor
            val connecting = s.connecting()
            val (shell, config) = s.held()
            assertNull(shell.afterSequence)
            // Nothing to confirm: the rows show at once, and writes still wait.
            s.host.chunk(shell, "${ConnectHost.snapshot(3, ConnectHost.thread("c"))}, ${ConnectHost.SYNCHRONIZED}")
            assertEquals(mapOf("c" to "c"), s.titles())
            assertFalse(s.state.canWrite)
            s.host.answerConfig(config)
            connecting.await(); s.live()
            assertEquals(1, s.host.count("SUB shell"))
        }
    }

    @Test fun aDescriptorWithoutAnOriginKeepsTheShellBehindTheConfig() {
        for (descriptor in listOf(ConnectHost.describe(version = null), ConnectHost.describe(capabilities = "{}"))) withCursor { s ->
            s.host.descriptor = descriptor; s.host.configEnvironment = ConnectHost.describe()
            val connecting = s.connecting()
            s.host.answerConfig(s.host.nextConfig())
            val shell = s.host.nextShell()
            assertEquals(10L, shell.afterSequence)
            val order = s.host.events.map { it.name }
            assertTrue(order.indexOf("CONFIG answered") < order.indexOf("SUB shell"))
            connecting.await()
            s.host.chunk(shell, "${ConnectHost.updated(11, "a", "A1")}, ${ConnectHost.SYNCHRONIZED}")
            assertEquals("A1", s.titles()["a"]); assertTrue(s.state.canWrite)
        }
    }

    @Test fun snapshotRequiredWhileUnconfirmedLoadsTheShellOnce() = withCursor { s ->
        val connecting = s.connecting()
        val (shell, config) = s.held()
        s.host.chunk(shell, """{"kind":"snapshot-required"}""")
        assertEquals("Not before the config", 0, s.host.count("GET /api/orchestration/shell"))
        s.host.answerConfig(config)
        connecting.await()
        // This host has no HTTP snapshot, so the socket's follows.
        val full = s.host.nextShell()
        assertNull(full.afterSequence)
        assertEquals(1, s.host.count("GET /api/orchestration/shell"))
        s.host.chunk(full, "${ConnectHost.snapshot(20, ConnectHost.thread("c"))}, ${ConnectHost.SYNCHRONIZED}")
        assertEquals(mapOf("c" to "c"), s.titles()); assertTrue(s.state.canWrite)
        assertEquals(2, s.host.count("SUB shell"))
    }

    /** T3 `Stream.make({ kind: "snapshot-required" })`: the stream ends right after it. */
    @Test fun aStreamThatEndsAfterSnapshotRequiredWaitsForTheConfig() = withCursor { s ->
        val connecting = s.connecting()
        val (shell, config) = s.held()
        s.host.chunk(shell, """{"kind":"snapshot-required"}""")
        s.host.end(shell)
        // Sent after the end on the same socket, so the end is handled before the connection is published.
        s.host.answerConfig(config)
        connecting.await()
        val full = s.host.nextShell()
        assertNull(full.afterSequence)
        assertEquals("Its own way first", 1, s.host.count("GET /api/orchestration/shell"))
        s.host.chunk(full, "${ConnectHost.snapshot(20, ConnectHost.thread("c"))}, ${ConnectHost.SYNCHRONIZED}")
        assertEquals(mapOf("c" to "c"), s.titles()); assertTrue(s.state.canWrite)
        assertEquals(1, s.host.count("WS upgrade")); assertEquals(2, s.host.count("SUB shell"))
    }

    @Test fun aHeldStreamThatEndsOtherwiseIsReplacedByASnapshot() {
        val failure = """{"_tag":"Failure","cause":[{"_tag":"Fail","error":{"_tag":"OrchestrationV2GetShellSnapshotError","message":"fixture"}}]}"""
        for (exit in listOf("""{"_tag":"Success","value":null}""", failure)) withCursor { s ->
            val connecting = s.connecting()
            val (shell, config) = s.held()
            s.host.chunk(shell, "${ConnectHost.updated(11, "a", "A1")}, ${ConnectHost.SYNCHRONIZED}")
            s.host.end(shell, exit)
            s.host.answerConfig(config)
            connecting.await()
            val full = s.host.nextShell()
            assertNull(full.afterSequence)
            s.assertUntouched()
            s.host.chunk(full, "${ConnectHost.snapshot(20, ConnectHost.thread("c"))}, ${ConnectHost.SYNCHRONIZED}")
            assertEquals(mapOf("c" to "c"), s.titles()); assertTrue(s.state.canWrite)
        }
    }

    @Test fun aMigrationOnlyOneSideNamesLeavesTheCursorToTheConfig() {
        val silent = """{"environmentId":"env","orchestrationProtocolVersion":2,"serverVersion":"1.2.3","capabilities":{"shellThreadFamilies":true}}"""
        // The config names a migration the descriptor leaves out, and the other way round; the cursor is the config's.
        for ((descriptor, config) in listOf(silent to ConnectHost.describe(), ConnectHost.describe() to silent)) withCursor(config) { s ->
            s.host.descriptor = descriptor; s.host.configEnvironment = config
            val connecting = s.connecting()
            s.host.answerConfig(s.host.nextConfig())
            val shell = s.host.nextShell()
            assertEquals(10L, shell.afterSequence)
            val order = s.host.events.map { it.name }
            assertTrue(order.indexOf("CONFIG answered") < order.indexOf("SUB shell"))
            connecting.await()
            s.host.chunk(shell, "${ConnectHost.updated(11, "a", "A1")}, ${ConnectHost.SYNCHRONIZED}")
            assertEquals("A1", s.titles()["a"]); assertTrue(s.state.canWrite)
        }
        // Neither names one: they agree.
        withCursor(silent) { s ->
            s.host.descriptor = silent
            val connecting = s.connecting()
            val (shell, config) = s.held()
            assertEquals(10L, shell.afterSequence)
            s.host.answerConfig(config); connecting.await()
        }
        // Another build is ruled out without a migration too.
        assertTrue(ShellOrigin("env", "1.2.4", null).rulesOut(origin))
        assertFalse(ShellOrigin("env", "1.2.3", null).rulesOut(origin))
    }

    @Test fun aServerThatIgnoresTheCursorReplacesTheRowsOnceConfirmed() = withCursor { s ->
        val connecting = s.connecting()
        val (shell, config) = s.held()
        s.host.chunk(shell, "${ConnectHost.snapshot(20, ConnectHost.thread("c"))}, ${ConnectHost.SYNCHRONIZED}")
        s.assertUntouched()
        s.host.answerConfig(config)
        connecting.await(); s.live()
        assertEquals(mapOf("c" to "c"), s.titles())
        assertEquals(20L, s.client.shellCacheEntry("env")!!.cursor!!.sequence)
    }

    @Test fun disconnectingWhileUnconfirmedLeavesNothingBehind() = withCursor { s ->
        val connecting = s.connecting()
        val (shell, _) = s.held()
        s.host.chunk(shell, "${ConnectHost.updated(11, "a", "A1")}, ${ConnectHost.SYNCHRONIZED}")
        s.client.disconnect()
        runCatching { connecting.await() }
        s.assertUntouched()
        s.host.holdConfig = false
        s.client.connect(s.host.environment())
        val again = s.host.nextShell()
        assertEquals("The cursor never moved past rows that were not applied", 10L, again.afterSequence)
        s.assertUntouched()
        s.host.chunk(again, "${ConnectHost.updated(11, "a", "A1")}, ${ConnectHost.SYNCHRONIZED}")
        assertEquals("A1", s.titles()["a"]); assertTrue(s.state.canWrite)
    }

    @Test fun aPullRightAfterTheConfigStillGetsAFullSnapshot() = withCursor { s ->
        val connecting = s.connecting()
        val (_, config) = s.held()
        s.host.answerConfig(config)
        connecting.await()
        val pull = async { s.client.refreshThreads() }
        val full = s.host.nextShell()
        assertNull(full.afterSequence)
        s.host.chunk(full, "${ConnectHost.snapshot(20, ConnectHost.thread("c"))}, ${ConnectHost.SYNCHRONIZED}")
        pull.await()
        assertEquals(mapOf("c" to "c"), s.titles())
    }
}
