package com.tajchert.trefoil

import android.os.Looper
import androidx.lifecycle.viewModelScope
import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.session.T3Client
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class TrefoilViewModelLifecycleTest {
    private lateinit var model: TrefoilViewModel
    private lateinit var client: T3Client
    private lateinit var mutable: MutableStateFlow<ClientState>
    private val environment = SavedEnvironment("fixture", "Fixture", "https://fixture.invalid", "fixture")
    private val sent = java.util.Collections.synchronizedList(mutableListOf<String>())

    @Before fun setUp() {
        model = TrefoilViewModel(RuntimeEnvironment.getApplication())
        client = TrefoilViewModel::class.java.getDeclaredField("client").apply { isAccessible = true }.get(model) as T3Client
        // Seed an established session without touching a real server or weakening production constructors.
        @Suppress("UNCHECKED_CAST")
        mutable = T3Client::class.java.getDeclaredField("mutable").apply { isAccessible = true }.get(client) as MutableStateFlow<ClientState>
        mutable.value = ClientState(environment = environment, connection = ConnectionStatus.Connected,
            selectedThreadId = "thread", canWrite = true)
        val socketType = Class.forName("okhttp3.WebSocket")
        val socket = Proxy.newProxyInstance(socketType.classLoader, arrayOf(socketType)) { _, method, args ->
            if (method.name == "send" && args?.singleOrNull() is String) {
                val frame = args.single() as String
                sent += frame
                // As a live server does, a pong arrives later as an inbound frame.
                if (answerPings && frame.contains("\"Ping\"")) android.os.Handler(Looper.getMainLooper()).post { deliver("""{"_tag":"Pong"}""") }
            }
            when (method.returnType) { java.lang.Boolean.TYPE -> true; java.lang.Long.TYPE -> 0L; else -> null }
        }
        T3Client::class.java.getDeclaredField("socket").apply { isAccessible = true }.set(client, socket)
        // Reconnects run real HTTP on Dispatchers.IO; a fast DNS failure for the fixture host could otherwise finish an attempt
        // inside a virtual-time step. Every request instead stays in flight until teardown, so phases follow virtual time only.
        val http = T3Client::class.java.getDeclaredField("http").apply { isAccessible = true }
        http.set(client, (http.get(client) as okhttp3.OkHttpClient).newBuilder()
            .addInterceptor { offline.await(); throw java.io.IOException("Fixture network is unreachable") }.build())
        // Route preflights have their own client; there only the fixture host hangs, so a test can still use an address that fails.
        val handshakes = T3Client::class.java.getDeclaredField("handshakeHttp").apply { isAccessible = true }
        handshakes.set(client, (handshakes.get(client) as okhttp3.OkHttpClient).newBuilder().addInterceptor { chain ->
            if (chain.request().url.host == "fixture.invalid") { offline.await(); throw java.io.IOException("Fixture network is unreachable") }
            chain.proceed(chain.request())
        }.build())
        setPongAge(0)
    }

    @After fun tearDown() { model.viewModelScope.cancel(); client.close(); offline.countDown() }

    /** Released at teardown; until then no request of the client gets an answer or an error. */
    private val offline = java.util.concurrent.CountDownLatch(1)

    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    /** When set, the fake socket answers every ping with a pong, as a healthy server does. Off by default for link-check tests. */
    private var answerPings = false
    /** Delivers [frame] as the live socket's listener does: counts it as an inbound frame, then decodes it. */
    private fun deliver(frame: String) {
        fun field(name: String) = T3Client::class.java.getDeclaredField(name).apply { isAccessible = true }
        synchronized(field("lifecycleLock").get(client)!!) {
            field("frameAt").setLong(client, System.currentTimeMillis())
            field("awaitingReply").setBoolean(client, false)
            @Suppress("UNCHECKED_CAST")
            (field("inboundFrames").get(client) as MutableStateFlow<Long>).value += 1
            receive(frame)
        }
    }
    private fun setPongAge(age: Long) = listOf("pongAt", "frameAt").forEach { T3Client::class.java.getDeclaredField(it).apply { isAccessible = true }.setLong(client, System.currentTimeMillis() - age) }

    private val shown = ThreadTarget("fixture", "thread")
    /** As after the open thread's projection arrived on an authorized connection: commands bound to it may go out. */
    private fun openFreshThread() = listOf("authorized", "threadReady").forEach {
        T3Client::class.java.getDeclaredField(it).apply { isAccessible = true }.setBoolean(client, true)
    }

    @Test fun aSecondQueueTapDuringAnInFlightOperationSendsNothing() {
        openFreshThread()
        mutable.value = mutable.value.copy(queueHeld = true, queuedMessages = listOf(QueuedMessage("run-q", "msg-q", "later", canSendNow = true)))
        model.resumeQueue(shown, null)
        model.resumeQueue(shown, null)
        model.steerQueued("run-q")
        model.cancelQueued("run-q")
        advance(500)
        assertEquals("only the first tap dispatches", 1, sent.count { it.contains("queue.resume") || it.contains("queued-run") || it.contains("queued-message") })
        assertEquals("and it is the Resume", 1, sent.count { it.contains("queue.resume") })
        assertEquals(setOf("fixture:thread"), model.queueOperationPending.value)
    }

    @Test fun resumeContinuesAStoppedRunOnceInsteadOfOnlyReleasingTheQueue() {
        openFreshThread()
        mutable.value = mutable.value.copy(runResume = RunResume("run-stopped"))
        model.resumeQueue(shown, "run-stopped")
        model.resumeQueue(shown, "run-stopped")
        advance(500)
        assertEquals(1, sent.count { it.contains("manualContinuationOfRunId") && it.contains("run-stopped") })
        assertEquals("the queue waits for the continuation's outcome", 0, sent.count { it.contains("queue.resume") })
        assertEquals(setOf("fixture:thread"), model.resumePending.value)
    }

    @Test fun aMessageSentBesideAResumeIsRefusedAndItsTextComesBack() {
        openFreshThread()
        mutable.value = mutable.value.copy(runResume = RunResume("run-stopped"))
        model.resumeQueue(shown, "run-stopped")
        model.submitMessage(com.tajchert.trefoil.ui.ComposerSubmission("s1", "fixture", "thread", "typed meanwhile"), null)
        advance(500)
        assertEquals(com.tajchert.trefoil.ui.SendOutcome.Failed, model.sendOutcomes.value["s1"])
        assertEquals(1, sent.count { it.contains("message.dispatch") })
    }

    @Test fun aResumeOrForkShownForAnotherThreadOrRunSendsNothing() {
        openFreshThread()
        mutable.value = mutable.value.copy(runResume = RunResume("run-stopped"), forkPoint = ThreadForkPoint("thread", "run-2", "msg-2"))
        model.resumeQueue(ThreadTarget("fixture", "other"), "run-stopped")
        model.resumeQueue(ThreadTarget("elsewhere", "thread"), "run-stopped")
        model.resumeQueue(shown, "run-older")
        advance(500)
        model.forkThread(shown, ThreadForkPoint("thread", "run-1", "msg-1"))
        advance(500)
        model.forkThread(ThreadTarget("elsewhere", "thread"), ThreadForkPoint("thread", "run-2", "msg-2"))
        advance(500)
        assertEquals(0, sent.count { it.contains("message.dispatch") || it.contains("queue.resume") || it.contains("thread.fork") })
        assertTrue(model.queueOperationPending.value.isEmpty() && !model.fork.value.busy)
    }

    @Test fun aSecondForkWhileOneIsInFlightSendsNothing() {
        openFreshThread()
        mutable.value = mutable.value.copy(forkPoint = ThreadForkPoint("thread", "run-1", "msg-1"))
        model.forkThread(shown, ThreadForkPoint("thread", "run-1", "msg-1"))
        model.forkThread(shown, ThreadForkPoint("thread", "run-1", "msg-1"))
        advance(500)
        assertEquals(1, sent.count { it.contains("thread.fork") })
        assertTrue(model.fork.value.inFlight && !model.fork.value.left)
        model.leaveFork()
        assertTrue(model.fork.value.inFlight && model.fork.value.left)
    }

    @Test fun stalePongReconnectsEvenWhenStateIsConnected() {
        model.pause()
        setPongAge(20_001)
        model.resume()
        assertEquals(ConnectionPhase.Testing, model.connectionAttempt.value.phase)
        assertTrue(model.connectionAttempt.value.id > 0)
    }

    @Test fun resumeWithinGraceKeepsLiveSessionAndDoesNotStartAConnectionAttempt() {
        model.pause()
        advance(59_000)
        assertEquals(ConnectionStatus.Connected, model.state.value.connection)
        model.resume()
        advance(2_000)
        assertEquals(ConnectionStatus.Connected, model.state.value.connection)
        assertTrue(model.state.value.canWrite)
        assertEquals("thread", model.state.value.selectedThreadId)
        assertEquals(ConnectionAttempt(), model.connectionAttempt.value)
    }

    @Test fun graceExpiresAndRetainsSelectionWithWritesDisabled() {
        model.pause()
        advance(BACKGROUND_CONNECTION_GRACE_MS + 1)
        assertEquals(ConnectionStatus.Disconnected, model.state.value.connection)
        assertFalse(model.state.value.canWrite)
        assertEquals("thread", model.state.value.selectedThreadId)
    }

    @Test fun nextPauseGetsANewGracePeriod() {
        model.pause(); advance(40_000); model.resume()
        model.pause(); advance(40_000)
        assertEquals(ConnectionStatus.Connected, model.state.value.connection)
        advance(20_001)
        assertEquals(ConnectionStatus.Disconnected, model.state.value.connection)
    }

    @Test fun socketLostDuringGraceStartsNormalReconnectOnResume() {
        model.pause(); advance(1_000)
        mutable.value = mutable.value.copy(connection = ConnectionStatus.Error, canWrite = false, error = "Connection lost")
        model.resume()
        assertEquals(ConnectionPhase.Testing, model.connectionAttempt.value.phase)
        assertTrue(model.connectionAttempt.value.id > 0)
    }

    @Test fun repeatedPauseDoesNotExtendGrace() {
        model.pause(); advance(40_000); model.pause(); advance(20_001)
        assertEquals(ConnectionStatus.Disconnected, model.state.value.connection)
    }

    private fun field(name: String) = TrefoilViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }

    /** As after a successful connect: the machine is saved and the view model owns the live connection. */
    private fun armLiveConnection() {
        val initialized = field("initialized").get(model) as kotlinx.coroutines.Deferred<*>
        val deadline = System.currentTimeMillis() + 30_000
        while (!initialized.isCompleted && System.currentTimeMillis() < deadline) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(5) }
        assertTrue(initialized.isCompleted)
        @Suppress("UNCHECKED_CAST")
        (field("_environments").get(model) as MutableStateFlow<List<SavedEnvironment>>).value = listOf(environment)
        field("liveEnvironment").set(model, environment)
    }
    private fun dropConnection() { mutable.value = mutable.value.copy(connection = ConnectionStatus.Error, canWrite = false, error = "Connection lost") }
    /** Keeps the next attempt in Testing, however fast the fixture host fails to resolve. */
    private fun holdConnects() = assertTrue((field("connectionMutex").get(model) as kotlinx.coroutines.sync.Mutex).tryLock())

    @Test fun unexpectedDropReconnectsThroughThePlanAfterABackoff() {
        armLiveConnection()
        dropConnection(); advance(1_999)
        assertEquals(ConnectionAttempt(), model.connectionAttempt.value)
        holdConnects()
        advance(1)
        assertEquals(ConnectionPhase.Testing, model.connectionAttempt.value.phase)
        assertTrue(model.connectionAttempt.value.id > 0)
    }

    /** Nothing listens there, so every attempt fails at once. */
    private val down = environment.copy(baseUrl = "https://127.0.0.1:1/")
    private fun armDownMachine(upFor: Long? = null) {
        armLiveConnection()
        @Suppress("UNCHECKED_CAST")
        (field("_environments").get(model) as MutableStateFlow<List<SavedEnvironment>>).value = listOf(down)
        field("liveEnvironment").set(model, down)
        mutable.value = mutable.value.copy(environment = down)
        upFor?.let { field("liveSince").set(model, android.os.SystemClock.elapsedRealtime()); advance(it) }
    }
    private fun attempts() = field("connectionEpoch").getLong(model)
    private fun episodeRuns() = (field("autoReconnectJob").get(model) as kotlinx.coroutines.Job?)?.isActive == true
    /** Lets a started attempt fail; the episode then waits again or has ended. */
    private fun settle() {
        val deadline = System.currentTimeMillis() + 30_000
        do { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(5) } while ((episodeRuns() && !field("autoReconnectWaiting").getBoolean(model)) && System.currentTimeMillis() < deadline)
        assertTrue(!episodeRuns() || field("autoReconnectWaiting").getBoolean(model))
    }
    private fun expectAttemptAfter(wait: Long) {
        val before = attempts()
        advance(wait - 1); assertEquals("Waits $wait ms", before, attempts())
        advance(1); assertEquals("After $wait ms", before + 1, attempts())
        settle()
    }

    @Test fun losingAStableConnectionRetriesAlmostAtOnceAndThenBacksOff() {
        armDownMachine(upFor = STABLE_CONNECTION_MS)
        val before = attempts()
        dropConnection(); advance(STABLE_RECONNECT_WAIT_MS.first - 1)
        assertEquals(before, attempts())
        advance(STABLE_RECONNECT_WAIT_MS.last - STABLE_RECONNECT_WAIT_MS.first + 1)
        assertEquals(before + 1, attempts())
        settle()
        AUTO_RECONNECT_BACKOFF_MS.forEach(::expectAttemptAfter)
    }

    @Test fun losingAShortLivedConnectionWaitsTheBackoff() {
        armDownMachine(upFor = STABLE_CONNECTION_MS - 1)
        dropConnection()
        expectAttemptAfter(2_000)
    }

    @Test fun inTheForegroundTheEpisodeGoesOnQuietlyWithLongerWaits() {
        armDownMachine()
        dropConnection()
        AUTO_RECONNECT_BACKOFF_MS.forEach(::expectAttemptAfter)
        val shown = model.connectionAttempt.value
        for (wait in listOf(30_000L, 60_000L, 120_000L, 240_000L, 300_000L, 300_000L)) expectAttemptAfter(wait)
        assertEquals("Nothing new on screen", shown, model.connectionAttempt.value)
        model.disconnect(); settle()
        val last = attempts()
        advance(600_000); assertEquals("The user's disconnect ends it", last, attempts())
    }

    @Test fun aNewNetworkEndsTheWaitOfAnEpisode() {
        model.onDefaultNetwork(1)
        armDownMachine()
        dropConnection()
        (AUTO_RECONNECT_BACKOFF_MS + 30_000L).forEach(::expectAttemptAfter)
        val before = attempts()
        model.onDefaultNetwork(1); advance(1_000); assertEquals("The same network changes nothing", before, attempts())
        model.onDefaultNetwork(2); advance(0); assertEquals(before + 1, attempts())
        settle(); expectAttemptAfter(5_000)
    }

    @Test fun aPauseEndsTheLongEpisodeAndTheReturnConnectsOnce() {
        armDownMachine()
        dropConnection()
        (AUTO_RECONNECT_BACKOFF_MS + 30_000L).forEach(::expectAttemptAfter)
        model.pause(); val before = attempts()
        advance(600_000); assertFalse(episodeRuns())
        val paused = attempts()
        assertTrue("No attempt in the background", paused - before <= 1)
        model.resume(); advance(0)
        assertEquals(paused + 1, attempts())
    }

    @Test fun aConnectTheUserStartsEndsTheWaitingEpisode() {
        armDownMachine()
        dropConnection(); advance(500)
        assertTrue(episodeRuns())
        model.connect(down)
        assertFalse(episodeRuns())
    }

    private fun nudge() = TrefoilViewModel::class.java.getDeclaredMethod("nudgeReconnectForUpdate", String::class.java).apply { isAccessible = true }.invoke(model, down.id)
    private fun waitOutTheShortAttempts() { armDownMachine(); dropConnection(); AUTO_RECONNECT_BACKOFF_MS.forEach(::expectAttemptAfter) }
    private fun expectNoMoreAttempts() {
        val deadline = System.currentTimeMillis() + 30_000
        while ((field("connectionJob").get(model) as kotlinx.coroutines.Job).isActive && System.currentTimeMillis() < deadline) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(5) }
        settle()
        val last = attempts(); advance(600_000); assertEquals(last, attempts())
    }

    @Test fun anUpdateNudgeThatFailsLeavesTheEpisodeGoing() {
        waitOutTheShortAttempts()
        repeat(2) {
            val before = attempts()
            assertEquals(ReconnectNudge.Started, nudge()); assertEquals(ReconnectNudge.InFlight, nudge())
            assertEquals(before + 1, attempts()); settle()
        }
        expectAttemptAfter(30_000); expectAttemptAfter(60_000)
        nudge(); model.disconnect(); expectNoMoreAttempts()
    }

    @Test fun aReturnThatFailsToConnectLeavesTheEpisodeGoing() {
        waitOutTheShortAttempts()
        // The second return interrupts the first one's attempt.
        repeat(2) { model.pause(); advance(1_000); val before = attempts(); model.resume(); advance(0); assertEquals(before + 1, attempts()) }
        settle()
        (AUTO_RECONNECT_BACKOFF_MS + 30_000L).forEach(::expectAttemptAfter)
        model.pause(); expectNoMoreAttempts()
    }

    @Test fun anAttemptThatFindsTheSignInRejectedEndsTheEpisode() {
        waitOutTheShortAttempts()
        nudge(); rejectSignIn(down.id); expectNoMoreAttempts()
    }

    @Test fun aReturnThatFindsTheSignInRejectedEndsTheEpisode() {
        waitOutTheShortAttempts()
        model.pause(); model.resume(); advance(0); rejectSignIn(down.id); expectNoMoreAttempts()
    }

    @Test fun aNudgeThatFailsOfflineWaitsForTheNetwork() {
        model.onDefaultNetwork(1)
        waitOutTheShortAttempts()
        nudge(); model.onDefaultNetworkLost(1); expectNoMoreAttempts()
        val before = attempts()
        model.onDefaultNetwork(2); advance(0); assertEquals(before + 1, attempts())
    }

    @Test fun aConnectTheUserStartedIsNotRetried() {
        waitOutTheShortAttempts()
        model.connect(down); expectNoMoreAttempts()
        // Nor is one that takes over from a nudge.
        armDownMachine(); mutable.value = mutable.value.copy(connection = ConnectionStatus.Connected); advance(0)
        dropConnection(); AUTO_RECONNECT_BACKOFF_MS.forEach(::expectAttemptAfter)
        nudge(); model.connect(down); expectNoMoreAttempts()
    }

    @Test fun aNetworkChangeAsksTheMachineOnEveryUsableRoute() {
        connectedWithALanRouteAbove()
        val asked = mutableListOf<List<String>>()
        val spy = object : TrefoilClient by client {
            override suspend fun verifyLinkAfterNetworkChange(timeoutMillis: Long, routes: List<EnvironmentRoute>): Boolean { asked += routes.map { it.baseUrl }; return true }
        }
        model.linkChecks = spy
        model.onDefaultNetwork(1); model.onDefaultNetwork(2); advance(0)
        assertEquals(1, asked.size)
        assertEquals(setOf("https://192.168.1.5/", environment.baseUrl), asked.single().toSet())
    }

    /** As after a connect the host refused (expired or revoked sign-in): [TrefoilViewModel.authRejected] holds the machine. */
    private fun rejectSignIn(id: String) {
        @Suppress("UNCHECKED_CAST")
        (field("_authRejected").get(model) as MutableStateFlow<Map<String, String>>).value = mapOf(id to "Session expired; pair again.")
    }

    @Test fun aRejectedSignInNeverReconnectsAutomaticallyButTheUserMayConnect() {
        armLiveConnection(); rejectSignIn(environment.id)
        dropConnection(); advance(30_000)
        assertEquals("No backoff episode", ConnectionAttempt(), model.connectionAttempt.value)
        model.onDefaultNetwork(1); model.onDefaultNetwork(2); advance(30_000)
        assertEquals("No reconnect on a network change", ConnectionAttempt(), model.connectionAttempt.value)
        model.connect(environment)
        assertEquals("A connect the user starts still runs", ConnectionPhase.Testing, model.connectionAttempt.value.phase)
    }

    @Test fun aRejectedSignInDroppedWhileOfflineIsNotReconnectedWhenANetworkReturns() {
        model.onDefaultNetwork(1); model.onDefaultNetworkLost(1)
        armLiveConnection(); rejectSignIn(environment.id)
        dropConnection(); advance(30_000)
        model.onDefaultNetwork(2); advance(30_000)
        assertEquals(ConnectionAttempt(), model.connectionAttempt.value)
    }

    @Test fun aRejectedSignInIsNotReconnectedOnResume() {
        armLiveConnection()
        model.pause()
        rejectSignIn(environment.id)
        dropConnection(); advance(1_000)
        model.resume(); advance(30_000)
        assertEquals(ConnectionAttempt(), model.connectionAttempt.value)
    }

    @Test fun anotherMachinesRejectedSignInLeavesThisOneReconnecting() {
        armLiveConnection(); rejectSignIn("other")
        holdConnects()
        dropConnection(); advance(2_000)
        assertEquals(ConnectionPhase.Testing, model.connectionAttempt.value.phase)
    }

    @Test fun reselectingTheLiveMachineFromTheListReusesTheSession() {
        armLiveConnection()
        // Back to the machine list leaves the session alone; tapping the same machine again must not reconnect.
        model.selectMachine(environment); advance(1_000)
        assertEquals(ConnectionAttempt(), model.connectionAttempt.value)
        assertEquals(ConnectionStatus.Connected, model.state.value.connection)
        assertTrue(model.state.value.canWrite)
        assertEquals("thread", model.state.value.selectedThreadId)
        assertNotNull(client.millisSinceLastPong())
        assertEquals(0, pings())
    }

    @Test fun reselectingAStaleLiveMachineReconnects() {
        armLiveConnection()
        setPongAge(RETAINED_CONNECTION_FRESHNESS_MS + 1)
        model.selectMachine(environment)
        assertEquals(ConnectionPhase.Testing, model.connectionAttempt.value.phase)
    }

    @Test fun selectingADifferentMachineClosesTheCurrentSession() {
        armLiveConnection()
        val other = SavedEnvironment("other", "Other", "https://other.invalid", "other")
        @Suppress("UNCHECKED_CAST")
        (field("_environments").get(model) as MutableStateFlow<List<SavedEnvironment>>).value = listOf(environment, other)
        model.selectMachine(other)
        assertEquals(ConnectionPhase.Testing, model.connectionAttempt.value.phase)
        val deadline = System.currentTimeMillis() + 30_000
        while (client.millisSinceLastPong() != null && System.currentTimeMillis() < deadline) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(5) }
        // The previous machine's socket is gone before the new machine is tried.
        assertNull(client.millisSinceLastPong())
        assertNotEquals(ConnectionStatus.Connected, model.state.value.connection)
        // Reselecting the machine being connected joins that attempt instead of starting another.
        val attempt = model.connectionAttempt.value.id
        model.selectMachine(other)
        if (model.connectionAttempt.value.phase == ConnectionPhase.Testing) assertEquals(attempt, model.connectionAttempt.value.id)
    }

    @Test fun userDisconnectNeverAutoReconnects() {
        armLiveConnection()
        model.disconnect(); advance(100)
        assertEquals(ConnectionStatus.Disconnected, model.state.value.connection)
        advance(30_000)
        assertEquals(ConnectionAttempt(), model.connectionAttempt.value)
    }

    @Test fun dropWhilePausedLeavesReconnectingToResume() {
        armLiveConnection()
        model.pause()
        dropConnection(); advance(30_000)
        assertEquals(ConnectionAttempt(), model.connectionAttempt.value)
    }

    @Test fun dropWhileOfflineReconnectsWhenANetworkReturns() {
        model.onDefaultNetwork(1); model.onDefaultNetworkLost(1)
        armLiveConnection()
        dropConnection(); advance(30_000)
        assertEquals(ConnectionAttempt(), model.connectionAttempt.value)
        holdConnects()
        model.onDefaultNetwork(2); advance(2_000)
        assertEquals(ConnectionPhase.Testing, model.connectionAttempt.value.phase)
    }

    private fun pings() = sent.count { it.contains("\"Ping\"") }

    @Test fun unchangedDefaultNetworkDoesNotCheckTheLink() {
        armLiveConnection()
        model.onDefaultNetwork(1); model.onDefaultNetwork(1); advance(30_000)
        assertEquals(0, pings())
        assertEquals(ConnectionStatus.Connected, model.state.value.connection)
        assertEquals(ConnectionAttempt(), model.connectionAttempt.value)
    }

    @Test fun networkChangePingsTheLinkAndASilentLinkReconnectsWithoutBackoff() {
        armLiveConnection()
        model.onDefaultNetwork(1); model.onDefaultNetwork(2); advance(0)
        assertEquals(1, pings())
        advance(LINK_CHECK_TIMEOUT_MS - 1)
        assertEquals(ConnectionStatus.Connected, model.state.value.connection)
        assertEquals(ConnectionAttempt(), model.connectionAttempt.value)
        holdConnects()
        advance(1)
        // Dropped and already walking the plan: no initial 2 s backoff.
        assertEquals(ConnectionPhase.Testing, model.connectionAttempt.value.phase)
        assertTrue(model.connectionAttempt.value.id > 0)
    }

    /** Connected on the public address of a machine that also has a learned LAN address; returns the preflighted routes. */
    private fun connectedWithALanRouteAbove(): List<String> {
        val preflights = mutableListOf<String>()
        model.routePreflight = { _, route, _, _ -> preflights += route.baseUrl; false }
        armLiveConnection()
        val withLan = environment.copy(routes = listOf(EnvironmentRoute(RouteKind.Lan, "https://192.168.1.5/", RouteSource.Learned)))
        @Suppress("UNCHECKED_CAST")
        (field("_environments").get(model) as MutableStateFlow<List<SavedEnvironment>>).value = listOf(withLan)
        mutable.value = mutable.value.copy(activeRoute = EnvironmentRoute(RouteKind.Public, environment.baseUrl, RouteSource.Paired))
        advance(0)
        return preflights
    }
    private fun watching() = (field("routeMonitor").get(model) as RouteMonitor).watching

    @Test fun wifiAfterPlainCellularChecksTheLanRouteAtOnceInsteadOfAfterTheInterval() {
        val preflights = connectedWithALanRouteAbove()
        assertNotNull(watching())
        model.onDefaultNetwork(1); model.onDefaultNetworkTransports(1, plainCellular = true); advance(0)
        assertNull("On plain cellular the LAN route is not watched", watching())
        // Wi-Fi becomes the default network; its transports arrive after the network itself.
        model.onDefaultNetwork(2); advance(100)
        assertNotNull(watching())
        assertEquals(listOf("https://192.168.1.5/"), preflights)
        model.onDefaultNetworkTransports(2, plainCellular = false); advance(100)
        assertEquals("The transports callback does not check a second time", 1, preflights.size)
    }

    @Test fun theSameNetworkLeavingPlainCellularChecksTheLanRouteAtOnce() {
        val preflights = connectedWithALanRouteAbove()
        model.onDefaultNetwork(1); model.onDefaultNetworkTransports(1, plainCellular = true); advance(0)
        assertNull(watching())
        model.onDefaultNetworkTransports(1, plainCellular = false); advance(100)
        assertNotNull(watching())
        assertEquals(listOf("https://192.168.1.5/"), preflights)
    }

    @Test fun answeredLinkCheckKeepsTheConnectionAndLaterDropsWaitTheBackoff() {
        armLiveConnection()
        model.onDefaultNetwork(1); model.onDefaultNetwork(2); advance(0)
        assertEquals(1, pings())
        deliver("""{"_tag":"Pong"}""")
        advance(LINK_CHECK_TIMEOUT_MS + 1)
        assertEquals(ConnectionStatus.Connected, model.state.value.connection)
        assertEquals(ConnectionAttempt(), model.connectionAttempt.value)
        dropConnection(); advance(1_999)
        assertEquals(ConnectionAttempt(), model.connectionAttempt.value)
        holdConnects()
        advance(1)
        assertEquals(ConnectionPhase.Testing, model.connectionAttempt.value.phase)
    }

    @Test fun filePickerKeepsSshLoginWhileGraceStillExpires() {
        val login = SshConnectionInput("Fixture", "fixture.invalid", "fixture")
        @Suppress("UNCHECKED_CAST")
        val pending = TrefoilViewModel::class.java.getDeclaredField("_sshLogin").apply { isAccessible = true }.get(model) as MutableStateFlow<SshConnectionInput?>
        pending.value = login
        model.sshFilePickerActive = true
        model.pause(); advance(BACKGROUND_CONNECTION_GRACE_MS + 1)
        assertEquals(login, model.sshLogin.value)
        assertEquals(ConnectionStatus.Disconnected, model.state.value.connection)
    }

    private fun shellSubscribes() = sent.mapNotNull { Regex(""""id":"(\d+)","tag":"orchestration.subscribeShell"""").find(it)?.groupValues?.get(1) }
    private fun seedShellStream() {
        T3Client::class.java.getDeclaredField("shellSubscription").apply { isAccessible = true }.set(client, "shell-0")
        T3Client::class.java.getDeclaredField("shellReady").apply { isAccessible = true }.setBoolean(client, true)
    }
    private fun receive(frame: String) = T3Client::class.java.getDeclaredMethod("receive", kotlinx.serialization.json.JsonObject::class.java).apply { isAccessible = true }
        .invoke(client, kotlinx.serialization.json.Json.parseToJsonElement(frame) as kotlinx.serialization.json.JsonObject)

    @Test fun pullToRefreshResubscribesTheShellAndReportsRefreshingUntilSynchronized() {
        seedShellStream()
        mutable.value = mutable.value.copy(threads = listOf(ThreadSummary("t", "p", "Fixture", "completed")))
        model.refresh(); advance(0)
        assertTrue(model.isRefreshing.value)
        val id = shellSubscribes().single()
        assertTrue(sent.any { it.contains("\"Interrupt\"") && it.contains("shell-0") })
        model.refresh(); advance(0)
        assertEquals("A refresh in flight is not restarted", 1, shellSubscribes().size)
        receive("""{"_tag":"Chunk","requestId":"$id","values":[{"kind":"snapshot","snapshot":{"projects":[],"threads":[{"id":"t","projectId":"p","title":"Fixture","status":"completed","pendingBackgroundTasks":[{"taskId":"a","kind":"subagent"}]}],"archivedThreads":[]}},{"kind":"synchronized"}]}""")
        advance(0)
        assertFalse(model.isRefreshing.value)
        assertTrue(model.state.value.threads.single().completionHeldBackgroundWork)
        assertTrue("Refresh is read-only", sent.none { it.contains("dispatchCommand") })
        assertEquals(ConnectionAttempt(), model.connectionAttempt.value)
    }

    @Test fun pullToRefreshWithoutALiveConnectionReconnects() {
        armLiveConnection() // A reconnect only runs for a saved machine.
        mutable.value = mutable.value.copy(connection = ConnectionStatus.Error)
        // Checked before the paused main looper runs: the fixture address fails fast once the shared HTTP client has
        // resolved it in an earlier test, which would settle the attempt (and the refresh) within advance(0).
        model.refresh()
        assertTrue(model.isRefreshing.value)
        assertEquals(ConnectionPhase.Testing, model.connectionAttempt.value.phase)
    }

    @Test fun resumeOnARetainedSessionSilentlyRereadsTheShell() {
        // The re-read stays unanswered here, so the stalled-socket probe pings the healthy socket while it waits.
        answerPings = true
        seedShellStream()
        // A quick app switch keeps the live stream as is.
        model.pause(); advance(5_000)
        model.resume(); advance(0)
        assertEquals(0, shellSubscribes().size)
        // A longer stay in the background re-reads the shell once.
        model.pause(); advance(RESUME_SHELL_REFRESH_MIN_BACKGROUND_MS + 1_000)
        model.resume(); advance(0)
        assertEquals(1, shellSubscribes().size)
        assertFalse(model.isRefreshing.value)
        // A repeat while that re-read is still pending does not stack another one.
        model.pause(); advance(RESUME_SHELL_REFRESH_MIN_BACKGROUND_MS + 1_000)
        model.resume(); advance(0)
        assertEquals(1, shellSubscribes().size)
        assertTrue("The unanswered re-read probed the socket", pings() > 0)
        assertEquals("A probe the socket answers keeps the session", ConnectionAttempt(), model.connectionAttempt.value)
    }

    /** Refuses Send now with the skill offer, and records each restart the user confirms. */
    private inner class SkillSendsSpy(var refusal: String? = null) : TrefoilClient by client {
        val restarts = mutableListOf<QueuedSkillRestart>()
        override suspend fun steerQueuedMessage(runId: String) { throw QueuedSkillNeedsNewTurn(skillOffer) }
        override suspend fun restartForQueuedSkill(restart: QueuedSkillRestart) {
            restarts += restart
            refusal?.let { throw QueuedSkillRestartRefused(it) }
        }
    }

    private val skillOffer = QueuedSkillRestart("fixture", "thread", "run-q", "run-1", "att-1")

    private fun offeredRestart(spy: SkillSendsSpy = SkillSendsSpy()): SkillSendsSpy {
        openFreshThread()
        mutable.value = mutable.value.copy(activeRunId = "run-1", runs = listOf(ConversationRun("run-1", "running", activeAttemptId = "att-1")),
            queuedMessages = listOf(QueuedMessage("run-q", "msg-q", "later", canSendNow = true)))
        model.queueSends = spy
        model.steerQueued("run-q")
        advance(500)
        assertEquals(skillOffer, model.skillRestart.value)
        return spy
    }

    @Test fun aSkillRestartOfferIsDroppedOnceWhatItWouldStopOrSendIsGone() {
        val changes = listOf<Pair<String, (ClientState) -> ClientState>>(
            "another thread" to { it.copy(selectedThreadId = "other") },
            "the message left the queue" to { it.copy(queuedMessages = emptyList()) },
            "another run is active" to { it.copy(activeRunId = "run-2") },
            "the run ended" to { it.copy(activeRunId = null) },
            "a new attempt" to { it.copy(runs = listOf(ConversationRun("run-1", "running", activeAttemptId = "att-2"))) },
        )
        val spy = offeredRestart()
        val shownState = mutable.value
        for ((name, change) in changes) {
            mutable.value = shownState; advance(0)
            model.steerQueued("run-q"); advance(500)
            assertEquals(name, skillOffer, model.skillRestart.value)
            mutable.value = change(shownState); advance(0)
            assertEquals(name, null, model.skillRestart.value)
            model.confirmSkillRestart(); advance(500)
        }
        assertTrue(spy.restarts.isEmpty())
    }

    @Test fun confirmingASkillRestartClearsTheOfferAndSendsExactlyOnce() {
        val spy = offeredRestart()
        model.confirmSkillRestart()
        model.confirmSkillRestart()
        advance(500)
        assertEquals(null, model.skillRestart.value)
        assertEquals(listOf(skillOffer), spy.restarts)
    }

    @Test fun aRefusedSkillRestartShowsTheServersReason() {
        val spy = offeredRestart(SkillSendsSpy(refusal = "The turn or queue changed."))
        model.confirmSkillRestart()
        advance(500)
        assertEquals("The turn or queue changed.", model.notice.value)
        assertEquals(null, model.skillRestart.value)
        assertEquals(1, spy.restarts.size)
    }

    /** Records which shell read each path asks for; each read waits for its gate, as a slow snapshot would. */
    private inner class ShellReadsSpy : TrefoilClient by client {
        val calls = mutableListOf<String>()
        var gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        override suspend fun refreshThreads() { calls += "refresh"; gate.await() }
        override suspend fun resyncThreads() { calls += "resync"; gate.await() }
    }

    @Test fun resumeCatchesTheShellUpWithAResyncWhilePullToRefreshStaysAFullSnapshot() {
        val spy = ShellReadsSpy()
        model.shellReads = spy
        model.pause(); advance(RESUME_SHELL_REFRESH_MIN_BACKGROUND_MS + 1_000)
        model.resume(); advance(0)
        assertEquals(listOf("resync"), spy.calls)
        assertFalse("A silent catch-up never shows the pull indicator", model.isRefreshing.value)
        // A second resume while the catch-up is pending does not stack another one.
        model.pause(); advance(RESUME_SHELL_REFRESH_MIN_BACKGROUND_MS + 1_000)
        model.resume(); advance(0)
        assertEquals(listOf("resync"), spy.calls)
        spy.gate.complete(Unit); advance(0)
        spy.gate = kotlinx.coroutines.CompletableDeferred()
        model.refresh(); advance(0)
        assertEquals(listOf("resync", "refresh"), spy.calls)
        assertTrue(model.isRefreshing.value)
        assertTrue("Shell reads are read-only", sent.none { it.contains("dispatchCommand") })
        assertEquals(ConnectionAttempt(), model.connectionAttempt.value)
    }

    @Test fun aFailedResumeCatchUpIsSilent() {
        val spy = ShellReadsSpy()
        model.shellReads = spy
        model.pause(); advance(RESUME_SHELL_REFRESH_MIN_BACKGROUND_MS + 1_000)
        model.resume(); advance(0)
        spy.gate.completeExceptionally(IllegalStateException("late snapshot")); advance(0)
        assertNull(model.notice.value)
        assertFalse(model.isRefreshing.value)
    }

    @Test fun theClientTheRenewerAndTheProbeShareTheProcessConnectionPool() {
        fun field(owner: Any, name: String): Any = owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner)
        fun pool(owner: Any) = (field(owner, "http") as okhttp3.OkHttpClient).connectionPool
        val shared = AppHttp.client.connectionPool
        assertSame(shared, pool(client))
        assertSame(shared, pool(field(model, "tokens")))
        assertSame(shared, pool(field(model, "environmentProbe")))
    }

    private val setup = SetupRetry("thread", "run-1", "T1")
    private fun offerSetup(retry: SetupRetry = setup) {
        openFreshThread()
        mutable.value = mutable.value.copy(activities = listOf(ToolActivity("e1", "Setup failed", kind = "error", status = "failed", setupRetry = retry)))
    }
    private fun retriesSent() = sent.filter { it.contains("prepared-run.retry") }
    private fun refuseLast(command: String) {
        val id = Regex(""""id":"(\d+)"""").find(sent.last { it.contains(command) })!!.groupValues[1]
        deliver("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Failure","cause":[{"_tag":"Fail","error":{"_tag":"OrchestrationV2DispatchCommandError","message":"Failed to dispatch orchestration V2 command","detail":"Another run is active."}}]}}""")
        advance(500)
    }

    @Test fun aSetupRetryIsSentOnceUntilAnotherAttemptStops() {
        offerSetup()
        model.retrySetup("fixture", setup); model.retrySetup("fixture", setup)
        advance(500)
        model.retrySetup("fixture", setup); advance(500)
        assertEquals(1, retriesSent().size)
        assertEquals(setOf(com.tajchert.trefoil.ui.setupRetryKey("fixture", setup)), model.setupRetriesSent.value)
        val next = setup.copy(stoppedAt = "T2")
        offerSetup(next)
        model.retrySetup("fixture", next); advance(500)
        assertEquals(2, retriesSent().size)
    }

    @Test fun aRefusedSetupRetryShowsTheReasonAndUnlocks() {
        offerSetup()
        model.retrySetup("fixture", setup); advance(500)
        refuseLast("prepared-run.retry")
        assertEquals("Could not retry the setup. Another run is active.", model.notice.value)
        assertTrue(model.setupRetriesSent.value.isEmpty())
        assertEquals("nothing is resent by itself", 1, retriesSent().size)
    }

    @Test fun aRefusedResumeShowsTheServersReason() {
        openFreshThread()
        mutable.value = mutable.value.copy(runResume = RunResume("run-stopped"))
        model.resumeQueue(shown, "run-stopped"); advance(500)
        refuseLast("manualContinuationOfRunId")
        assertEquals("Could not resume the thread. Another run is active.", model.notice.value)
        assertTrue(model.resumePending.value.isEmpty())
    }
}
