package com.tajchert.trefoil.widget

import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.session.T3Client
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UsageWidgetSyncTest {
    private val environment = SavedEnvironment("sync", "Machine", "https://example.invalid", "fake")
    private val scheduler = TestCoroutineScheduler()
    private val scope = CoroutineScope(StandardTestDispatcher(scheduler) + SupervisorJob())
    private val real = T3Client(scope)
    private val mutable = MutableStateFlow(ClientState(environment = environment, connection = ConnectionStatus.Connected, canReadUsage = true))
    private val refreshes = AtomicInteger()
    private var sync: UsageWidgetSync? = null

    private val client = object : TrefoilClient by real {
        override val state: StateFlow<ClientState> = mutable
        override suspend fun refreshUsageLimits(automatic: Boolean): Boolean { refreshes.incrementAndGet(); return true }
        override suspend fun usageReport(range: UsageRange, timeZone: String, awaitRefresh: Boolean): UsageReport =
            throw UsageException(UsageFailure.Unsupported, "Not in this fixture")
    }

    /** An earlier test class can leave the process-wide store locked: its write resumes on a main looper that no longer runs. */
    @Before fun freshStore() = UsageWidgetStore::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)

    /** Lets the widget store finish its write first: the store is process-wide, and a read stopped on this test's dispatcher would keep it locked. */
    @After fun tearDown() { run(); sync?.close(); scope.cancel(); scheduler.runCurrent(); real.close() }

    private fun start(foreground: Boolean) {
        sync = UsageWidgetSync(RuntimeEnvironment.getApplication(), scope, client, MutableStateFlow(listOf(environment)),
            foreground = flowOf(foreground), placed = { true }, placement = { true })
    }

    /** Runs what is due now, waiting in real time for the store's file writes, without moving the virtual clock. */
    private fun run(millis: Long = 300, until: () -> Boolean = { false }) {
        val deadline = System.currentTimeMillis() + millis
        do { scheduler.runCurrent(); Thread.sleep(5) } while (!until() && System.currentTimeMillis() < deadline)
    }

    private fun refreshesOnlyOnceTheShellHasBeenLiveForAMoment(foreground: Boolean) {
        start(foreground)
        run()
        scheduler.advanceTimeBy(60_000); run()
        assertEquals("Readable, but no live shell yet", 0, refreshes.get())
        mutable.value = mutable.value.copy(shellLive = true)
        run()
        scheduler.advanceTimeBy(LAUNCH_SETTLE_MS - 1); run()
        assertEquals("The first rows come first", 0, refreshes.get())
        // A slow store write starts the collector's wait later, so the clock keeps moving until the refresh.
        scheduler.advanceTimeBy(1); run(30_000) { refreshes.get() > 0 || kotlin.run { scheduler.advanceTimeBy(10); false } }
        assertEquals(1, refreshes.get())
    }

    @Test fun theForegroundLoopRefreshesOnlyOnceTheShellHasSettled() = refreshesOnlyOnceTheShellHasBeenLiveForAMoment(foreground = true)
    @Test fun aChangedProjectionRefreshesOnlyOnceTheShellHasSettled() = refreshesOnlyOnceTheShellHasBeenLiveForAMoment(foreground = false)
}
