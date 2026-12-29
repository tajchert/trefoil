package com.tajchert.trefoil

import com.tajchert.trefoil.core.model.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ServerUpdateControllerTest {
    private val machine = SavedEnvironment("env", "Studio", "https://example.test", "token")
    private val selfUpdating = ServerMaintenance("env", "0.37.0", ServerSelfUpdateKind.BootService, false, true, true, null, null, true)

    private class Client(initial: ClientState, maintenance: ServerMaintenance?) : TrefoilClient {
        override val state = MutableStateFlow(initial)
        override val serverMaintenance = MutableStateFlow(maintenance)
        var check: suspend () -> ServerReleaseCheck = { ServerReleaseCheck("0.37.0", "0.38.0", 41) }
        var install: suspend (onStage: (ServerUpdateStage) -> Unit) -> ServerUpdateAccepted = { ServerUpdateAccepted("0.38.0", "boot-service", "upd-1") }
        var ready: suspend () -> ServerLifecycleReady = { throw ServerUpdateException("not ready") }
        val installs = mutableListOf<Triple<String, String, Int?>>()
        override suspend fun checkServerRelease(environmentId: String) = check()
        override suspend fun serverLifecycleReady(environmentId: String, timeoutMillis: Long) = ready()
        override suspend fun updateServer(environmentId: String, targetVersion: String, targetDatabaseMigration: Int?, onStage: (ServerUpdateStage) -> Unit): ServerUpdateAccepted {
            installs += Triple(environmentId, targetVersion, targetDatabaseMigration)
            return install(onStage)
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

    private fun live() = ClientState(environment = machine, connection = ConnectionStatus.Connected, shellLive = true)
    private fun committed(version: String = "0.38.0", id: String = "upd-1") =
        ServerLifecycleReady("2026-12-18T10:00:00Z", version, ServerUpdateOutcome(id, "0.37.0", "0.38.0", "committed", null))

    private class Store : ServerUpdateAutoCheckStore {
        val times = mutableMapOf<String, Long>()
        override fun lastCheck(environmentId: String) = times[environmentId]
        override fun recordCheck(environmentId: String, at: Long) { times[environmentId] = at }
        val found = mutableMapOf<String, ServerReleaseCheck>()
        override fun foundRelease(environmentId: String) = found[environmentId]
        override fun recordFoundRelease(environmentId: String, check: ServerReleaseCheck?) { if (check == null) found.remove(environmentId) else found[environmentId] = check }
    }

    private class Rig(val scope: CoroutineScope, val client: Client, val controller: ServerUpdateController, val nudges: MutableList<String>, val tracked: IntArray)

    private var wall = 1_000_000L
    private fun TestScope.rig(maintenance: ServerMaintenance?, state: ClientState = live(), store: ServerUpdateAutoCheckStore? = null, nudge: () -> ReconnectNudge = { ReconnectNudge.Started }): Rig {
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler))
        val client = Client(state, maintenance)
        val nudges = mutableListOf<String>()
        val tracked = IntArray(1)
        val controller = ServerUpdateController(scope, client, track = { tracked[0]++; it() },
            nudgeReconnect = { nudges += it; nudge() }, now = { testScheduler.currentTime }, autoCheckStore = store, wallClock = { wall })
        return Rig(scope, client, controller, nudges, tracked)
    }

    @Test fun checkOffersTheNewerVersionAndReadsOnly() = runTest {
        val r = rig(selfUpdating)
        r.controller.check(); runCurrent()
        assertEquals(ServerUpdateState.Checked("env", ServerReleaseCheck("0.37.0", "0.38.0", 41)), r.controller.state.value.update)
        assertTrue(r.client.installs.isEmpty())
        assertEquals(0, r.tracked[0])
        r.scope.cancel()
    }

    @Test fun aFailedCheckShowsItsMessage() = runTest {
        val r = rig(selfUpdating)
        r.client.check = { throw ServerUpdateException("Could not reach GitHub.") }
        r.controller.check(); runCurrent()
        val failed = r.controller.state.value.update as ServerUpdateState.Failed
        assertEquals("Could not reach GitHub.", failed.message)
        r.scope.cancel()
    }

    @Test fun nothingIsCheckedOrSentWhileStaleOrDisconnected() = runTest {
        val stale = rig(selfUpdating, live().copy(shellLive = false))
        stale.controller.check(); runCurrent()
        assertEquals(ServerUpdateState.Idle, stale.controller.state.value.update)
        val r = rig(selfUpdating)
        r.controller.check(); runCurrent()
        r.client.state.value = live().copy(shellLive = false)
        r.controller.update(); runCurrent()
        assertTrue(r.client.installs.isEmpty())
        r.client.state.value = live().copy(connection = ConnectionStatus.Reconnecting)
        r.controller.update(); runCurrent()
        assertTrue(r.client.installs.isEmpty())
        stale.scope.cancel(); r.scope.cancel()
    }

    @Test fun neverSendsWithoutSelfUpdateOrWhenManagedOrWithoutTheGrant() = runTest {
        for (m in listOf(
            selfUpdating.copy(selfUpdate = null), selfUpdating.copy(selfUpdate = ServerSelfUpdateKind.DesktopManaged),
            selfUpdating.copy(canMaintain = false), selfUpdating.copy(updatesManagedBy = "Acme"), selfUpdating.copy(environmentId = "other"),
        )) {
            val r = rig(m)
            r.controller.check(); runCurrent()
            r.controller.update(); runCurrent()
            assertTrue("$m", r.client.installs.isEmpty())
            assertEquals(0, r.tracked[0])
            r.scope.cancel()
        }
    }

    @Test fun aReleaseTheServerRefusedIsNeverSent() = runTest {
        val r = rig(selfUpdating.copy(refusedUpdates = mapOf("0.38.0" to "old launcher")))
        r.controller.check(); runCurrent()
        r.controller.update(); runCurrent()
        assertTrue(r.client.installs.isEmpty())
        assertEquals(0, r.tracked[0])
        assertEquals("old launcher", (r.controller.state.value.update as ServerUpdateState.Failed).message)
        r.scope.cancel()
    }

    @Test fun updateWithoutACheckedReleaseDoesNothing() = runTest {
        val r = rig(selfUpdating)
        r.controller.update(); runCurrent()
        assertTrue(r.client.installs.isEmpty())
        r.client.check = { ServerReleaseCheck("0.37.0", null) }
        r.controller.check(); runCurrent()
        r.controller.update(); runCurrent()
        assertTrue(r.client.installs.isEmpty())
        r.scope.cancel()
    }

    @Test fun showsStagesThenRestartsReconnectsAndVerifiesTheNewVersion() = runTest {
        val r = rig(selfUpdating)
        r.controller.check(); runCurrent()
        val seen = mutableListOf<ServerUpdateStage>()
        r.client.install = { onStage ->
            onStage(ServerUpdateStage.Downloading); seen += (r.controller.state.value.update as ServerUpdateState.Running).stage
            onStage(ServerUpdateStage.Installing); seen += (r.controller.state.value.update as ServerUpdateState.Running).stage
            ServerUpdateAccepted("0.38.0", "boot-service", "upd-1")
        }
        r.controller.update(); runCurrent()
        assertEquals(listOf(ServerUpdateStage.Downloading, ServerUpdateStage.Installing), seen)
        assertEquals(listOf(Triple("env", "0.38.0", 41)), r.client.installs)
        assertEquals(1, r.tracked[0])
        // Still on the old connection: its replayed ready names no outcome for this update, so keep waiting.
        r.client.ready = { ServerLifecycleReady("t", "0.37.0", null) }
        advanceTimeBy(3_000); runCurrent()
        assertTrue(r.controller.state.value.update is ServerUpdateState.Running)
        assertTrue(r.nudges.isEmpty())
        // The socket drops: nudge once a second while it is not connected.
        r.client.state.value = live().copy(connection = ConnectionStatus.Reconnecting, shellLive = false)
        advanceTimeBy(3_000); runCurrent()
        assertTrue(r.nudges.size >= 3)
        assertEquals(ServerUpdateStage.Resuming, (r.controller.state.value.update as ServerUpdateState.Running).stage)
        // Back, on the new version.
        r.client.state.value = live()
        r.client.ready = { committed() }
        advanceTimeBy(2_000); runCurrent()
        assertEquals(ServerUpdateState.Succeeded("env", "0.38.0"), r.controller.state.value.update)
        assertEquals(1, r.client.installs.size)
        r.scope.cancel()
    }

    @Test fun withoutAnUpdateIdTheReportedVersionDecides() = runTest {
        val r = rig(selfUpdating)
        r.client.install = { ServerUpdateAccepted("0.38.0", "respawn", null) }
        r.controller.check(); runCurrent(); r.controller.update(); runCurrent()
        r.client.ready = { ServerLifecycleReady("t", "0.37.0", null) }
        advanceTimeBy(2_000); runCurrent()
        assertTrue(r.controller.state.value.update is ServerUpdateState.Running)
        r.client.ready = { ServerLifecycleReady("t2", "0.38.0", null) }
        advanceTimeBy(2_000); runCurrent()
        assertEquals(ServerUpdateState.Succeeded("env", "0.38.0"), r.controller.state.value.update)
        r.scope.cancel()
    }

    @Test fun aRefusedOrUncommittedUpdateFailsWithItsReason() = runTest {
        val r = rig(selfUpdating)
        r.controller.check(); runCurrent(); r.controller.update(); runCurrent()
        r.client.ready = { ServerLifecycleReady("t", "0.37.0", ServerUpdateOutcome("upd-1", "0.37.0", "0.38.0", "failed", "Install failed: disk full.")) }
        advanceTimeBy(1_500); runCurrent()
        assertEquals("Install failed: disk full.", (r.controller.state.value.update as ServerUpdateState.Failed).message)
        val s = rig(selfUpdating)
        s.controller.check(); runCurrent(); s.controller.update(); runCurrent()
        s.client.ready = { ServerLifecycleReady("t", "0.37.0", ServerUpdateOutcome("upd-1", "0.37.0", "0.38.0", "rolled-back", null)) }
        advanceTimeBy(1_500); runCurrent()
        assertEquals(SERVER_UPDATE_LAUNCHER_MESSAGE, (s.controller.state.value.update as ServerUpdateState.Failed).message)
        r.scope.cancel(); s.scope.cancel()
    }

    @Test fun aNewReadyWithoutThisUpdatesCommitFailsAndTheOldServersReplayIsIgnored() = runTest {
        val r = rig(selfUpdating)
        r.client.ready = { ServerLifecycleReady("old", "0.37.0", null) }
        r.controller.check(); runCurrent(); r.controller.update(); runCurrent()
        advanceTimeBy(3_000); runCurrent()
        assertTrue(r.controller.state.value.update is ServerUpdateState.Running)
        r.client.ready = { committed(id = "someone-else") }
        advanceTimeBy(1_500); runCurrent()
        assertEquals(SERVER_UPDATE_LAUNCHER_MESSAGE, (r.controller.state.value.update as ServerUpdateState.Failed).message)
        r.scope.cancel()
    }

    @Test fun aCommitMustNameTheTargetAndTheServerMustBeOnIt() = runTest {
        for (ready in listOf(
            ServerLifecycleReady("new", "0.37.0", ServerUpdateOutcome("upd-1", "0.37.0", "0.38.0", "committed", null)),
            ServerLifecycleReady("new", "0.38.0", ServerUpdateOutcome("upd-1", "0.37.0", "0.39.0", "committed", null)),
        )) {
            val r = rig(selfUpdating)
            r.client.ready = { ServerLifecycleReady("old", "0.37.0", null) }
            r.controller.check(); runCurrent(); r.controller.update(); runCurrent()
            r.client.ready = { ready }
            advanceTimeBy(1_500); runCurrent()
            assertTrue("$ready", r.controller.state.value.update is ServerUpdateState.Failed)
            r.scope.cancel()
        }
    }

    @Test fun withoutAnIdANewReadyOnTheOldVersionFailsEarly() = runTest {
        val r = rig(selfUpdating)
        r.client.install = { ServerUpdateAccepted("0.38.0", "respawn", null) }
        r.client.ready = { ServerLifecycleReady("old", "0.37.0", null) }
        r.controller.check(); runCurrent(); r.controller.update(); runCurrent()
        r.client.ready = { ServerLifecycleReady("new", "0.37.0", null) }
        advanceTimeBy(1_500); runCurrent()
        assertTrue(r.controller.state.value.update is ServerUpdateState.Failed)
        r.scope.cancel()
    }

    @Test fun capabilitiesAreKeptThroughTheRestartAndDroppedAfterwards() = runTest {
        val r = rig(selfUpdating)
        r.controller.check(); runCurrent(); r.controller.update(); runCurrent()
        r.client.state.value = live().copy(connection = ConnectionStatus.Reconnecting, shellLive = false)
        r.client.serverMaintenance.value = null
        advanceTimeBy(2_000); runCurrent()
        assertEquals(selfUpdating, r.controller.maintenance.value)
        assertTrue(r.controller.state.value.update is ServerUpdateState.Running)
        r.controller.dismiss(); runCurrent()
        assertNull(r.controller.maintenance.value)
        r.scope.cancel()
    }

    @Test fun stopWaitingSendsNothingAndAllowsACheck() = runTest {
        val r = rig(selfUpdating)
        r.controller.check(); runCurrent(); r.controller.update(); runCurrent()
        assertEquals(ServerUpdateStage.Resuming, (r.controller.state.value.update as ServerUpdateState.Running).stage)
        r.controller.dismiss(); runCurrent()
        assertEquals(ServerUpdateState.Idle, r.controller.state.value.update)
        val nudged = r.nudges.size
        advanceTimeBy(5_000); runCurrent()
        assertEquals(nudged, r.nudges.size)
        r.controller.check(); runCurrent()
        assertTrue(r.controller.state.value.update is ServerUpdateState.Checked)
        assertEquals(1, r.client.installs.size)
        r.scope.cancel()
    }

    @Test fun anotherSelectedMachineIsShownNotRetried() = runTest {
        val r = rig(selfUpdating, nudge = { ReconnectNudge.OtherMachine })
        r.controller.check(); runCurrent(); r.controller.update(); runCurrent()
        r.client.state.value = live().copy(connection = ConnectionStatus.Disconnected, shellLive = false)
        advanceTimeBy(2_000); runCurrent()
        assertTrue(r.controller.state.value.otherMachine)
        assertFalse(r.controller.state.value.reconnectToFinish)
        r.scope.cancel()
    }

    @Test fun serverRefusalFailsAndANotSentOrUncertainSendIsNeverResent() = runTest {
        val r = rig(selfUpdating)
        r.client.install = { throw ServerUpdateException("The server cannot update itself.") }
        r.controller.check(); runCurrent(); r.controller.update(); runCurrent()
        assertEquals("The server cannot update itself.", (r.controller.state.value.update as ServerUpdateState.Failed).message)
        r.controller.update(); runCurrent()
        assertEquals(1, r.client.installs.size)
        val u = rig(selfUpdating)
        u.client.install = { throw UncertainOutcomeException("lost") }
        u.controller.check(); runCurrent(); u.controller.update(); runCurrent()
        val failed = u.controller.state.value.update as ServerUpdateState.Failed
        assertTrue(failed.message.startsWith("The update may have started"))
        u.client.state.value = live().copy(connection = ConnectionStatus.Reconnecting)
        u.client.state.value = live()
        advanceTimeBy(5_000); runCurrent()
        u.controller.update(); runCurrent()
        assertEquals(1, u.client.installs.size)
        r.scope.cancel(); u.scope.cancel()
    }

    @Test fun aSecondUpdateCannotStartBesideARunningOne() = runTest {
        val r = rig(selfUpdating)
        r.controller.check(); runCurrent()
        r.client.install = { kotlinx.coroutines.awaitCancellation() }
        r.controller.update(); runCurrent()
        r.controller.update(); r.controller.check(); runCurrent()
        assertEquals(1, r.client.installs.size)
        assertTrue(r.controller.state.value.update is ServerUpdateState.Running)
        r.controller.dismiss()
        assertTrue(r.controller.state.value.update is ServerUpdateState.Running)
        r.scope.cancel()
    }

    @Test fun neverReconnectsOverALoginPromptAndAsksTheUserInstead() = runTest {
        var result = ReconnectNudge.NeedsUser
        val r = rig(selfUpdating, nudge = { result })
        r.controller.check(); runCurrent(); r.controller.update(); runCurrent()
        r.client.state.value = live().copy(connection = ConnectionStatus.Disconnected, shellLive = false)
        advanceTimeBy(2_000); runCurrent()
        assertTrue(r.controller.state.value.reconnectToFinish)
        result = ReconnectNudge.InFlight
        advanceTimeBy(2_000); runCurrent()
        assertFalse(r.controller.state.value.reconnectToFinish)
        r.scope.cancel()
    }

    @Test fun givesUpAfterThirtyTwoMinutes() = runTest {
        val r = rig(selfUpdating)
        r.controller.check(); runCurrent(); r.controller.update(); runCurrent()
        r.client.state.value = live().copy(connection = ConnectionStatus.Reconnecting, shellLive = false)
        advanceTimeBy(31 * 60_000L); runCurrent()
        assertTrue(r.controller.state.value.update is ServerUpdateState.Running)
        advanceTimeBy(2 * 60_000L); runCurrent()
        val failed = r.controller.state.value.update as ServerUpdateState.Failed
        assertTrue(failed.message.contains("32 minutes"))
        assertEquals(1, r.client.installs.size)
        r.scope.cancel()
    }

    @Test fun switchingMachinesDropsAResultButKeepsFollowingARunningUpdate() = runTest {
        val r = rig(selfUpdating)
        r.controller.check(); runCurrent()
        r.client.state.value = live().copy(environment = machine.copy(id = "other"))
        runCurrent()
        assertEquals(ServerUpdateState.Idle, r.controller.state.value.update)
        r.scope.cancel()
    }

    private val sixHours = 6 * 60 * 60 * 1000L

    @Test fun autoCheckShowsATargetOnceAndReadsOnly() = runTest {
        val r = rig(selfUpdating, store = Store())
        var calls = 0
        r.client.check = { calls++; ServerReleaseCheck("0.37.0", "0.38.0", 41) }
        runCurrent()
        assertEquals(1, calls)
        assertEquals(ServerUpdateState.Checked("env", ServerReleaseCheck("0.37.0", "0.38.0", 41)), r.controller.state.value.update)
        assertTrue(r.client.installs.isEmpty()); assertEquals(0, r.tracked[0])
        r.client.serverMaintenance.value = selfUpdating.copy(serverVersion = "0.37.1"); runCurrent()
        assertEquals(1, calls)
        r.scope.cancel()
    }

    @Test fun autoCheckIsSilentWhileRunning() = runTest {
        val r = rig(selfUpdating, store = Store())
        r.client.check = { kotlinx.coroutines.delay(1_000); ServerReleaseCheck("0.37.0", "0.38.0") }
        runCurrent()
        assertEquals(ServerUpdateState.Idle, r.controller.state.value.update)
        r.scope.cancel()
    }

    @Test fun autoCheckThrottlesForSixHoursThenRunsAgain() = runTest {
        val store = Store()
        val r = rig(null, store = store)
        var calls = 0
        r.client.check = { calls++; ServerReleaseCheck("0.37.0", null) }
        r.client.serverMaintenance.value = selfUpdating; runCurrent()
        assertEquals(1, calls)
        wall += sixHours - 1
        r.client.serverMaintenance.value = null; runCurrent(); r.client.serverMaintenance.value = selfUpdating; runCurrent()
        assertEquals(1, calls)
        wall += 1
        r.client.serverMaintenance.value = null; runCurrent(); r.client.serverMaintenance.value = selfUpdating; runCurrent()
        assertEquals(2, calls)
        r.scope.cancel()
    }

    @Test fun autoCheckFailureOrNoTargetStaysIdle() = runTest {
        val failing = rig(selfUpdating, store = Store())
        failing.client.check = { throw ServerUpdateException("offline") }
        runCurrent()
        assertEquals(ServerUpdateState.Idle, failing.controller.state.value.update)
        val current = rig(selfUpdating, store = Store())
        current.client.check = { ServerReleaseCheck("0.37.0", null) }
        runCurrent()
        assertEquals(ServerUpdateState.Idle, current.controller.state.value.update)
        failing.scope.cancel(); current.scope.cancel()
    }

    @Test fun autoCheckSkipsManagedDisconnectedOrBusyCards() = runTest {
        var calls = 0
        val managed = rig(selfUpdating.copy(updatesManagedBy = "Acme"), store = Store())
        managed.client.check = { calls++; ServerReleaseCheck("0.37.0", "0.38.0") }
        val off = rig(selfUpdating, live().copy(connection = ConnectionStatus.Reconnecting), store = Store())
        off.client.check = { calls++; ServerReleaseCheck("0.37.0", "0.38.0") }
        runCurrent()
        assertEquals(0, calls)
        val shown = rig(null, store = Store())
        shown.client.check = { calls++; ServerReleaseCheck("0.37.0", null) }
        shown.controller.check(); runCurrent()
        assertEquals(1, calls)
        shown.client.serverMaintenance.value = selfUpdating; runCurrent()
        assertEquals(1, calls)
        managed.scope.cancel(); off.scope.cancel(); shown.scope.cancel()
    }

    @Test fun autoCheckIsOffWithoutAStore() = runTest {
        val r = rig(selfUpdating)
        var calls = 0
        r.client.check = { calls++; ServerReleaseCheck("0.37.0", "0.38.0") }
        runCurrent()
        assertEquals(0, calls)
        r.scope.cancel()
    }

    @Test fun aFailedOrDiscardedAutoCheckDoesNotStartTheWindow() = runTest {
        val store = Store()
        val r = rig(selfUpdating, store = store)
        r.client.check = { throw ServerUpdateException("offline") }
        runCurrent()
        assertNull(store.times["env"])
        r.scope.cancel()
        val s2 = Store()
        val d = rig(null, store = s2)
        d.client.check = { kotlinx.coroutines.delay(1_000); ServerReleaseCheck("0.37.0", "0.38.0") }
        d.client.serverMaintenance.value = selfUpdating; runCurrent()
        d.client.state.value = live().copy(environment = machine.copy(id = "other")); runCurrent()
        advanceTimeBy(2_000); runCurrent()
        assertNull(s2.times["env"]); assertNull(s2.found["env"])
        d.scope.cancel()
    }

    @Test fun aFoundReleaseIsShownAgainWithoutARequestUntilTheServerCatchesUp() = runTest {
        val store = Store()
        val r = rig(null, store = store)
        var calls = 0
        r.client.check = { calls++; ServerReleaseCheck("0.37.0", "0.38.0", 41) }
        r.client.serverMaintenance.value = selfUpdating; runCurrent()
        assertEquals(1, calls)
        assertEquals("0.38.0", store.found["env"]?.targetVersion)
        r.controller.dismiss(); runCurrent()
        val again = r.controller.state.value.update as ServerUpdateState.Checked
        assertEquals(1, calls)
        assertEquals(ServerReleaseCheck("0.37.0", "0.38.0", 41), again.check)
        r.controller.dismiss()
        r.client.serverMaintenance.value = selfUpdating.copy(serverVersion = "0.38.0"); runCurrent()
        assertEquals(ServerUpdateState.Idle, r.controller.state.value.update)
        assertNull(store.found["env"])
        r.scope.cancel()
    }

    @Test fun switchingMachinesMidCheckDoesNotSkipTheNewOne() = runTest {
        val store = Store()
        val r = rig(selfUpdating, store = store)
        val asked = mutableListOf<String>()
        r.client.check = { asked += "x"; kotlinx.coroutines.delay(10_000); ServerReleaseCheck("0.37.0", "0.38.0") }
        runCurrent()
        assertEquals(1, asked.size)
        r.client.state.value = live().copy(environment = machine.copy(id = "b"))
        r.client.serverMaintenance.value = selfUpdating.copy(environmentId = "b"); runCurrent()
        assertEquals(2, asked.size)
        r.scope.cancel()
    }
}
