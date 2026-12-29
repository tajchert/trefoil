package com.tajchert.trefoil

import com.tajchert.trefoil.core.model.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderUpdateControllerTest {
    private val machine = SavedEnvironment("env", "Studio", "https://example.test", "token")

    private fun advisory(status: String = "behind_latest", canUpdate: Boolean = true, command: String? = "npm i -g codex", latest: String? = "0.46.0") =
        ProviderVersionAdvisory(status, "0.45.0", latest, command, canUpdate)
    private fun codex(advisory: ProviderVersionAdvisory? = advisory(), state: ProviderUpdateState? = null, enabled: Boolean = true, id: String = "codex") =
        ProviderInstance(id, "codex", "Codex", enabled = enabled, versionAdvisory = advisory, updateState = state)
    private fun claude(advisory: ProviderVersionAdvisory? = advisory(command = "claude update")) =
        ProviderInstance("claude", "claudeAgent", "Claude", versionAdvisory = advisory)

    private fun live(vararg providers: ProviderInstance, manage: Boolean = true, shell: Boolean = true, connection: ConnectionStatus = ConnectionStatus.Connected) =
        ClientState(environment = machine, connection = connection, shellLive = shell, canManageProviders = manage, providers = providers.toList())

    private class Client(initial: ClientState) : TrefoilClient {
        override val state = MutableStateFlow(initial)
        val sent = mutableListOf<Triple<String, String, String>>()
        var send: suspend (instanceId: String) -> Unit = {}
        override suspend fun updateProvider(environmentId: String, driver: String, instanceId: String, targetVersion: String?) {
            sent += Triple(environmentId, driver, instanceId)
            send(instanceId)
        }
        override suspend fun pair(pairingUrl: String, name: String, allowInsecureHttp: Boolean) = error("unused")
        override suspend fun connect(environment: SavedEnvironment) = Unit
        override suspend fun disconnect() = Unit
        override suspend fun selectThread(threadId: String) = Unit
        override suspend fun sendMessage(text: String) = Unit
        override suspend fun respond(requestId: String, decision: String, answers: Map<String, List<String>>) = Unit
        override suspend fun reconnect() = Unit
        override fun close() = Unit
    }

    private var clock = "2026-12-18T10:00:00Z"

    private class Rig(val scope: CoroutineScope, val client: Client, val controller: ProviderUpdateController, val tracked: IntArray)

    private fun TestScope.rig(state: ClientState): Rig {
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler))
        val client = Client(state)
        val tracked = IntArray(1)
        return Rig(scope, client, ProviderUpdateController(scope, client, track = { tracked[0]++; it() }, now = { java.time.Instant.parse(clock) }), tracked)
    }

    // --- rows ---

    @Test fun rowsOfferBehindEnabledAgentsOnePerDriver() {
        val rows = agentUpdateRows(listOf(codex(), codex(id = "codex_work"), claude(), codex(advisory(status = "current"), id = "x"), ProviderInstance("grok", "grok", versionAdvisory = advisory(status = "unknown"))))
        assertEquals(listOf("Claude", "Codex"), rows.map { it.name })
        assertEquals("codex", rows.first { it.driver == "codex" }.instanceId) // the default instance represents its driver
        assertTrue(rows.all { it.oneClick && it.behind })
    }

    @Test fun disabledOrUnreportedAgentsAreNotOffered() {
        assertTrue(agentUpdateRows(listOf(codex(enabled = false), codex(advisory = null, id = "b"))).isEmpty())
        assertTrue(agentUpdateRows(listOf(codex(advisory(latest = null)))).isEmpty())
    }

    @Test fun cannotUpdateMeansCommandOnly() {
        val row = agentUpdateRows(listOf(codex(advisory(canUpdate = false)))).single()
        assertFalse(row.oneClick)
        assertEquals("npm i -g codex", row.updateCommand)
    }

    @Test fun instancesOfADriverWithDifferentCommandsAreNotOneClick() {
        val rows = agentUpdateRows(listOf(codex(), codex(advisory(command = "other"), id = "codex_work")))
        assertFalse(rows.single().oneClick)
        assertFalse(agentUpdateRows(listOf(codex(), codex(advisory(canUpdate = false), id = "codex_work"))).single().oneClick)
    }

    @Test fun anActiveUpdateIsListedAndBlocksOneClick() {
        val rows = agentUpdateRows(listOf(codex(state = ProviderUpdateState("running")), claude()))
        val codexRow = rows.first { it.driver == "codex" }
        assertTrue(codexRow.active); assertFalse(codexRow.oneClick)
        assertTrue(agentUpdateRows(listOf(codex(advisory(status = "current"), ProviderUpdateState("queued")))).single().active)
    }

    @Test fun aFailedLookupIsSaidUnlessAnEarlierUpdateStillCounts() {
        val failed = advisory(status = "unknown", latest = null).copy(checkFailed = true)
        val row = agentUpdateRows(listOf(codex(failed))).single()
        assertTrue(row.checkFailed); assertFalse(row.behind); assertFalse(row.oneClick)
        assertTrue("Nothing this app could update", agentUpdateRows(listOf(codex(failed.copy(canUpdate = false)))).isEmpty())
        val known = agentUpdateRows(listOf(codex(advisory().copy(checkFailed = true)))).single()
        assertTrue(known.behind); assertTrue(known.oneClick); assertFalse(known.checkFailed)
        for (compatibility in listOf("broken", "unsupported")) {
            val bad = agentUpdateRows(listOf(codex(advisory().copy(checkFailed = true)).copy(latestVersionCompatibility = compatibility))).single()
            assertTrue(compatibility, bad.checkFailed); assertFalse(compatibility, bad.behind); assertNull(compatibility, bad.latestVersion)
        }
    }

    // --- controller ---

    @Test fun updatesOneConfirmedAgentOnceThroughTheTrackedMutation() = runTest {
        val r = rig(live(codex(), claude()))
        r.client.send = { id -> r.client.state.value = live(codex(advisory(status = "current"), ProviderUpdateState("succeeded")), claude()) }
        r.controller.update("codex"); runCurrent()
        assertEquals(listOf(Triple("env", "codex", "codex")), r.client.sent)
        assertEquals(1, r.tracked[0])
        assertEquals(AgentRun.Succeeded, r.controller.state.value.runs["codex"])
        r.scope.cancel()
    }

    @Test fun updateAllSendsEveryOfferableAgentOneAfterTheOther() = runTest {
        val r = rig(live(codex(), claude(), ProviderInstance("cursor", "cursor", versionAdvisory = advisory(canUpdate = false))))
        var concurrent = 0; var peak = 0
        r.client.send = { id ->
            concurrent++; peak = maxOf(peak, concurrent); kotlinx.coroutines.yield(); concurrent--
            r.client.state.value = r.client.state.value.copy(providers = r.client.state.value.providers.map {
                if (it.instanceId == id) it.copy(versionAdvisory = advisory(status = "current"), updateState = ProviderUpdateState("succeeded")) else it
            })
        }
        r.controller.updateAll(listOf("codex", "claude")); runCurrent()
        assertEquals(setOf("claude", "codex"), r.client.sent.map { it.third }.toSet())
        assertEquals(1, peak)
        assertEquals(2, r.tracked[0])
        assertFalse(r.controller.state.value.updatingAll)
        r.scope.cancel()
    }
    @Test fun nothingIsSentWhenStaleDisconnectedOrWithoutPermission() = runTest {
        for (state in listOf(live(codex(), shell = false), live(codex(), connection = ConnectionStatus.Disconnected), live(codex(), manage = false), ClientState())) {
            val r = rig(state)
            r.controller.update("codex"); r.controller.updateAll(listOf("codex", "claude")); runCurrent()
            assertTrue(r.client.sent.isEmpty())
            assertEquals(0, r.tracked[0])
            r.scope.cancel()
        }
    }

    @Test fun commandOnlyAndRunningAgentsAreNeverSent() = runTest {
        val r = rig(live(codex(advisory(canUpdate = false)), claude(), ProviderInstance("x", "grok", versionAdvisory = advisory(), updateState = ProviderUpdateState("running"))))
        r.controller.update("codex"); runCurrent()
        assertTrue(r.client.sent.isEmpty())
        r.controller.update("claude"); runCurrent() // another agent is running: wait
        assertTrue(r.client.sent.isEmpty())
        r.scope.cancel()
    }

    @Test fun aSecondRequestWhileOneIsInFlightIsIgnored() = runTest {
        val r = rig(live(codex(), claude()))
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        r.client.send = { gate.await() }
        r.controller.update("codex"); runCurrent()
        r.controller.update("claude"); r.controller.update("codex"); r.controller.updateAll(listOf("codex", "claude")); runCurrent()
        assertEquals(1, r.client.sent.size)
        assertTrue(r.controller.state.value.sending)
        gate.complete(Unit); runCurrent()
        r.scope.cancel()
    }

    @Test fun aRefusalShowsTheServersReason() = runTest {
        val r = rig(live(codex()))
        r.client.send = { throw ServerUpdateException("npm is not installed on the server.") }
        r.controller.update("codex"); runCurrent()
        assertEquals(AgentRun.Failed("npm is not installed on the server."), r.controller.state.value.runs["codex"])
        r.scope.cancel()
    }

    @Test fun anUnknownOutcomeIsReportedAndNeverResent() = runTest {
        val r = rig(live(codex()))
        r.client.send = { throw UncertainOutcomeException("lost") }
        r.controller.update("codex"); runCurrent()
        assertEquals(AgentRun.Unknown("2026-12-18T10:00:00Z"), r.controller.state.value.runs["codex"])
        r.client.state.value = live(codex()) // reconnect with the same catalog: nothing resends by itself
        runCurrent()
        assertEquals(1, r.client.sent.size)
        r.scope.cancel()
    }

    @Test fun aNormalReturnIsSuccessEvenWithAStaleCatalog() = runTest {
        val r = rig(live(codex(state = ProviderUpdateState("failed", message = "old failure", finishedAt = "2026-12-18T09:00:00Z"))))
        r.controller.update("codex"); advanceUntilIdle()
        assertEquals(AgentRun.Succeeded, r.controller.state.value.runs["codex"])
        r.controller.dismiss("codex")
        assertTrue(r.controller.state.value.runs.isEmpty())
        r.scope.cancel()
    }

    @Test fun anUnknownOutcomeFollowsTheCatalog() {
        val sent = "2026-12-18T10:00:00Z"
        val run = AgentRun.Unknown(sent)
        fun row(state: ProviderUpdateState?) = agentUpdateRows(listOf(codex(state = state)), mapOf("codex" to run)).single()
        assertEquals(run, resolveRun(run, row(null)))
        assertEquals(run, resolveRun(run, row(ProviderUpdateState("failed", message = "old", finishedAt = "2026-12-18T09:00:00Z"))))
        assertEquals(AgentRun.Sending, resolveRun(run, row(ProviderUpdateState("running"))))
        assertEquals(AgentRun.Succeeded, resolveRun(run, row(ProviderUpdateState("succeeded", finishedAt = "2026-12-18T10:05:00Z"))))
        assertEquals(AgentRun.Failed("EACCES"), resolveRun(run, row(ProviderUpdateState("failed", message = "EACCES", finishedAt = "2026-12-18T10:05:00Z"))))
        assertEquals(AgentRun.Failed("Provider update failed."), resolveRun(run, row(ProviderUpdateState("unchanged", finishedAt = "2026-12-18T10:05:00Z"))))
    }

    @Test fun brokenOrUnsupportedLatestVersionsAreNotOffered() {
        assertTrue(agentUpdateRows(listOf(codex().copy(latestVersionCompatibility = "broken"))).isEmpty())
        assertTrue(agentUpdateRows(listOf(codex().copy(latestVersionCompatibility = "unsupported"))).isEmpty())
        assertEquals(1, agentUpdateRows(listOf(codex().copy(latestVersionCompatibility = "compatible"))).size)
    }

    @Test fun updateAllOnlySendsTheConfirmedAgents() = runTest {
        val r = rig(live(codex(), claude()))
        r.controller.updateAll(listOf("claude")); advanceUntilIdle()
        assertEquals(listOf("claude"), r.client.sent.map { it.third })
        assertNull(r.controller.state.value.runs["codex"])
        r.scope.cancel()
    }

    @Test fun anAgentThatStoppedBeingOfferableIsSkippedBeforeItsSend() = runTest {
        val r = rig(live(claude(), codex()))
        r.client.send = { id -> // the first agent's update also brings codex up to date
            r.client.state.value = r.client.state.value.copy(providers = r.client.state.value.providers.map {
                if (it.instanceId == "codex") it.copy(versionAdvisory = advisory(status = "current")) else it })
        }
        r.controller.updateAll(listOf("claude", "codex")); advanceUntilIdle()
        assertEquals(listOf("claude"), r.client.sent.map { it.third })
        assertNull(r.controller.state.value.runs["codex"])
        r.scope.cancel()
    }

    @Test fun aRunSurvivesTheRepresentativeInstanceFlipping() {
        val rows = agentUpdateRows(listOf(codex(advisory(status = "current")), codex(advisory(status = "current"), id = "codex_work")), mapOf("codex" to AgentRun.Succeeded))
        assertEquals("codex", rows.single().driver)
    }

    @Test fun switchingMachinesDuringTheSendDropsTheResultWhenItEnds() = runTest {
        val r = rig(live(codex()))
        r.client.send = { r.client.state.value = r.client.state.value.copy(environment = machine.copy(id = "other")) }
        r.controller.update("codex"); advanceUntilIdle()
        assertTrue(r.controller.state.value.runs.isEmpty())
        assertNull(r.controller.state.value.environmentId)
        r.scope.cancel()
    }

    @Test fun switchingMachinesDropsTheResult() = runTest {
        val r = rig(live(codex()))
        r.controller.update("codex"); advanceUntilIdle()
        assertNotNull(r.controller.state.value.environmentId)
        r.client.state.value = r.client.state.value.copy(environment = machine.copy(id = "other"))
        runCurrent()
        assertTrue(r.controller.state.value.runs.isEmpty())
        r.scope.cancel()
    }
}
