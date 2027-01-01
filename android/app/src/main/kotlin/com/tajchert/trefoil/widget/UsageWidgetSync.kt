package com.tajchert.trefoil.widget

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import com.tajchert.trefoil.core.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.ZoneId

internal const val WIDGET_FETCH_INTERVAL_MS = 10 * 60_000L
/** How long the foreground loop waits before looking for a newly placed widget. */
private const val WIDGET_UNPLACED_CHECK_MS = 5 * 60_000L
private const val WIDGET_MIN_WAIT_MS = 30_000L
/** Provider check times alone move the "limits updated" stamp at most this often. */
internal const val WIDGET_CHECK_BUMP_MS = 5 * 60_000L
/** A fetch the worker runs through the app's own connection must not outlive WorkManager's patience. */
internal const val WIDGET_LIVE_FETCH_TIMEOUT_MS = 60_000L

/** How long the shell has to be live before launch work that can wait starts, so it does not compete with the first rows. */
internal const val LAUNCH_SETTLE_MS = 2_000L

/** Suspends until [ready] has held for [LAUNCH_SETTLE_MS] without a break. */
@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun Flow<ClientState>.awaitSettled(ready: (ClientState) -> Boolean) {
    map(ready).distinctUntilChanged().mapLatest { if (it) delay(LAUNCH_SETTLE_MS); it }.first { it }
}

/** The widget's reads compete with nothing the user waits for: they start once the shell has settled. */
private fun usageReadable(state: ClientState) = state.shellLive && state.connection == ConnectionStatus.Connected && state.canReadUsage

/**
 * The widget's view of the providers. `checkedAt` moves on every server status check without any limit changing and no widget
 * shows it, so it is blanked: a check-time-only change leaves the projection equal and writes nothing. Freshness advances
 * through [UsageWidgetSync]'s throttled fetch instead.
 */
internal fun widgetProviders(providers: List<ProviderInstance>) = providers.filter { it.enabled }.map {
    UsageWidgetProvider(it.instanceId, it.driver, it.displayName ?: it.driver,
        it.usageLimits?.copy(unavailableMessage = null, checkedAt = ""))
}

/** [checkMoved]: a provider check time moved (not shown, see [widgetProviders]); that alone advances the stamp, at most every [WIDGET_CHECK_BUMP_MS]. */
internal fun mergeWidgetSnapshot(old: UsageWidgetSnapshot?, environment: SavedEnvironment,
    providers: List<UsageWidgetProvider>, now: Long, background: Boolean, checkMoved: Boolean = false): UsageWidgetSnapshot {
    val base = old?.takeIf { it.environmentId == environment.id }
        ?: UsageWidgetSnapshot(environment.id, environment.name, now)
    val changed = base.providers != providers
    val checked = checkMoved && base.limitsUpdatedAtMillis.let { last -> last == null || now - last !in 0 until WIDGET_CHECK_BUMP_MS }
    val next = base.copy(machineName = environment.name, providers = providers, backgroundRefresh = background,
        limitsUpdatedAtMillis = if (changed || checked) now else base.limitsUpdatedAtMillis)
    return if (next != base) next.copy(updatedAtMillis = now) else next
}

internal fun mergeWidgetReport(old: UsageWidgetSnapshot?, report: UsageReport, now: Long): UsageWidgetSnapshot? {
    if (old == null || old.environmentId != report.environmentId) return old
    // Instance ids of access requests are not persisted; only whether any agent still waits.
    val safe = report.copy(sources = report.sources.map { it.copy(message = null) }, accessRequests = emptyList())
    val pending = report.accessRequests.isNotEmpty()
    if (old.reports[report.range] == safe && old.usageAccessPending == pending) return old
    return old.copy(reports = old.reports + (report.range to safe), updatedAtMillis = now, usageAccessPending = pending,
        lastError = null, lastErrorAtMillis = null)
}

internal class WidgetFetchThrottle {
    private val attempts = mutableMapOf<String, Long>()
    /** [force] (a user's refresh) ignores the interval but still records the attempt. */
    fun acquire(id: String, now: Long, force: Boolean = false): Boolean {
        val previous = attempts[id]
        if (!force && previous != null && now - previous in 0 until WIDGET_FETCH_INTERVAL_MS) return false
        attempts[id] = now
        return true
    }
    /** A fetch that never finished (cancelled) must not hold the interval; the next one may start at once. */
    fun release(id: String) { attempts.remove(id) }
    /** Milliseconds until [acquire] would succeed for [id]; 0 when it would now. */
    fun waitMillis(id: String, now: Long): Long {
        val previous = attempts[id] ?: return 0
        return (WIDGET_FETCH_INTERVAL_MS - (now - previous)).coerceIn(0, WIDGET_FETCH_INTERVAL_MS)
    }
}

/**
 * Whether the app has a started activity, from the process lifecycle (so it is right even when the view model is created after
 * the first activity started). The polling below runs only then. The observer is attached on the main thread and replays the
 * current state first.
 */
internal object UsageWidgetForeground {
    val foreground: Flow<Boolean> = callbackFlow {
        val owner = ProcessLifecycleOwner.get()
        val observer = LifecycleEventObserver { _, _ -> trySend(owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) }
        withContext(Dispatchers.Main.immediate) { owner.lifecycle.addObserver(observer) }
        awaitClose { Handler(Looper.getMainLooper()).post { owner.lifecycle.removeObserver(observer) } }
    }.distinctUntilChanged()
}

/** Placement is checked once per foreground visit, so the periodic job is also enqueued once there, not every minute. */
internal suspend fun refreshWidgetPlacement(context: Context): Boolean {
    if (!usageWidgetsPlaced(context)) return false
    UsageWidgetRefresh.schedulePeriodic(context)
    return true
}

/** Queries the socket directly so worker skip decisions never depend on a delayed flow collector. */
internal object UsageWidgetLiveConnection {
    @Volatile var state: (() -> ClientState)? = null
    /** Reads usage through the app's own connection ([force]: a user's refresh, not the periodic one); null when none is open. */
    @Volatile var refresh: (suspend (force: Boolean) -> Unit)? = null
    fun environmentId(): String? = state?.invoke()?.let {
        it.environment?.id?.takeIf { _ -> it.connection == ConnectionStatus.Connected }
    }
}

internal suspend fun usageWidgetsPlaced(context: Context): Boolean {
    val manager = GlanceAppWidgetManager(context)
    return UsageWidgets.all.any { manager.getGlanceIds(it.javaClass).isNotEmpty() }
}

/** What the widget needs from the client state; equal projections write nothing. [checks] are the provider check times. */
private data class WidgetProjection(val environment: SavedEnvironment, val providers: List<UsageWidgetProvider>,
    val canReadUsage: Boolean, val checks: List<String?>)

/** Owns only widget reads; errors never enter the app's error state or disconnect its client. */
class UsageWidgetSync(private val context: Context, private val scope: CoroutineScope,
    private val client: TrefoilClient, environments: StateFlow<List<SavedEnvironment>>,
    foreground: Flow<Boolean> = UsageWidgetForeground.foreground,
    /** Whether any widget is on the home screen. */
    private val placed: suspend () -> Boolean = { usageWidgetsPlaced(context) },
    /** The same, asked once per foreground round, which also keeps the periodic job scheduled. */
    private val placement: suspend () -> Boolean = { refreshWidgetPlacement(context) }) {
    private val store = UsageWidgetStore.get(context)
    private val throttle = WidgetFetchThrottle()
    private val fetching = Mutex()
    private val liveState = { client.state.value }
    private val liveRefresh: suspend (Boolean) -> Unit = { force -> fetch(force) }
    init {
        UsageWidgetLiveConnection.state = liveState
        UsageWidgetLiveConnection.refresh = liveRefresh
        scope.launch {
            var settling: Job? = null
            combine(client.state.map { state ->
                val environment = state.environment?.takeIf { _ -> state.connection == ConnectionStatus.Connected }
                environment?.let { WidgetProjection(it, widgetProviders(state.providers), state.canReadUsage,
                    state.providers.filter { p -> p.enabled }.map { p -> p.usageLimits?.checkedAt }) }
            }.distinctUntilChanged(), environments) { projection, saved ->
                projection?.copy(environment = saved.firstOrNull { it.id == projection.environment.id } ?: projection.environment.forStorage())
            }.distinctUntilChanged().collect { projection ->
                if (projection != null) {
                    try {
                        store.update { mergeWidgetSnapshot(it, projection.environment, projection.providers,
                            System.currentTimeMillis(), widgetRefreshEligible(projection.environment, emptyList()), checkMoved = true) }
                        // One wait at a time; the read itself runs apart, so a later change is not held up by a slow one.
                        if (projection.canReadUsage && settling?.isActive != true) settling = scope.launch {
                            client.state.awaitSettled(::usageReadable)
                            scope.launch {
                                try { if (placed()) fetch() }
                                catch (e: CancellationException) { throw e }
                                catch (_: Exception) { /* Widget failures are isolated from the app connection. */ }
                            }
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { /* A later projection can retry storage. */ }
                }
            }
        }
        scope.launch {
            // Only while the app is on screen. In the background the periodic WorkManager job keeps the widget current: it reads
            // through this client while the connection is open (UsageWidgetLiveConnection.refresh), or opens its own otherwise,
            // so no timer wakes the process here. Each visit checks placement once.
            foreground.collectLatest { visible ->
                if (!visible) return@collectLatest
                while (true) {
                    // Suspend until a readable connection exists instead of polling for one.
                    client.state.awaitSettled(::usageReadable)
                    var wait = WIDGET_UNPLACED_CHECK_MS
                    try {
                        if (placement()) {
                            fetch()
                            val id = client.state.value.environment?.id
                            wait = if (id == null) WIDGET_FETCH_INTERVAL_MS
                            else throttle.waitMillis(id, System.currentTimeMillis()).coerceAtLeast(WIDGET_MIN_WAIT_MS)
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { /* Launcher/work scheduling failures must not affect the app. */ }
                    delay(wait)
                }
            }
        }
    }
    suspend fun report(report: UsageReport) { store.update { mergeWidgetReport(it, report, System.currentTimeMillis()) } }
    suspend fun forget(id: String) { store.update { it?.takeUnless { snapshot -> snapshot.environmentId == id } } }
    fun close() {
        if (UsageWidgetLiveConnection.state === liveState) UsageWidgetLiveConnection.state = null
        if (UsageWidgetLiveConnection.refresh === liveRefresh) UsageWidgetLiveConnection.refresh = null
    }

    private suspend fun fetch(force: Boolean = false) {
        val state = client.state.value
        val environment = state.environment ?: return
        if (state.connection != ConnectionStatus.Connected || !state.canReadUsage ||
            !throttle.acquire(environment.id, System.currentTimeMillis(), force)) return
        try {
            fetching.withLock { read(environment, state) }
        } catch (e: CancellationException) {
            // An interrupted read (scope or worker cancelled, timeout) must not hold the interval against the next one.
            throttle.release(environment.id)
            throw e
        }
    }

    private suspend fun read(environment: SavedEnvironment, state: ClientState) {
        // Ensure the first reports have a snapshot even if the mapping collector is still starting.
        store.update { mergeWidgetSnapshot(it, environment.forStorage(), widgetProviders(state.providers),
            System.currentTimeMillis(), widgetRefreshEligible(environment, emptyList())) }
        var limitsFailed = false
        var reportsFailed = false
        try { client.refreshUsageLimits(automatic = true) } catch (e: CancellationException) { throw e } catch (_: Exception) { limitsFailed = true }
        for (range in UsageRange.entries) {
            try {
                val provisional = client.usageReport(range, ZoneId.systemDefault().id, false)
                report(provisional)
                if (provisional.refreshing) report(client.usageReport(range, ZoneId.systemDefault().id, true))
            } catch (e: CancellationException) { throw e } catch (_: Exception) { reportsFailed = true }
        }
        // A completed read is the freshness signal: provider check times no longer reach the store (see widgetProviders). The
        // limits stamp depends on the limits read alone, so one failing report range cannot freeze it.
        val failed = limitsFailed || reportsFailed
        val now = System.currentTimeMillis()
        store.update { old -> if (old?.environmentId != environment.id) old else old.copy(
            lastError = if (failed) "Could not refresh usage." else null,
            lastErrorAtMillis = if (failed) now else null,
            updatedAtMillis = if (failed) old.updatedAtMillis else now,
            limitsUpdatedAtMillis = if (limitsFailed) old.limitsUpdatedAtMillis else now) }
    }
}
