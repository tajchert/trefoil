package com.tajchert.trefoil.widget

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import androidx.glance.appwidget.GlanceAppWidgetManager
import com.tajchert.trefoil.core.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.time.ZoneId

internal const val WIDGET_FETCH_INTERVAL_MS = 10 * 60_000L
/** How long the foreground loop waits before looking for a newly placed widget. */
private const val WIDGET_UNPLACED_CHECK_MS = 5 * 60_000L
private const val WIDGET_MIN_WAIT_MS = 30_000L

/**
 * The widget's view of the providers. `checkedAt` moves on every server status check without any limit changing and no widget
 * shows it, so it is blanked: a check-time-only change leaves the projection equal and writes nothing. Freshness advances
 * through [UsageWidgetSync]'s throttled fetch instead.
 */
internal fun widgetProviders(providers: List<ProviderInstance>) = providers.filter { it.enabled }.map {
    UsageWidgetProvider(it.instanceId, it.driver, it.displayName ?: it.driver,
        it.usageLimits?.copy(unavailableMessage = null, checkedAt = ""))
}

internal fun mergeWidgetSnapshot(old: UsageWidgetSnapshot?, environment: SavedEnvironment,
    providers: List<UsageWidgetProvider>, now: Long, background: Boolean): UsageWidgetSnapshot {
    val base = old?.takeIf { it.environmentId == environment.id }
        ?: UsageWidgetSnapshot(environment.id, environment.name, now)
    val changed = base.providers != providers
    val next = base.copy(machineName = environment.name, providers = providers, backgroundRefresh = background,
        limitsUpdatedAtMillis = if (changed) now else base.limitsUpdatedAtMillis)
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
    fun acquire(id: String, now: Long): Boolean {
        val previous = attempts[id]
        if (previous != null && now - previous in 0 until WIDGET_FETCH_INTERVAL_MS) return false
        attempts[id] = now
        return true
    }
    /** Milliseconds until [acquire] would succeed for [id]; 0 when it would now. */
    fun waitMillis(id: String, now: Long): Long {
        val previous = attempts[id] ?: return 0
        return (WIDGET_FETCH_INTERVAL_MS - (now - previous)).coerceIn(0, WIDGET_FETCH_INTERVAL_MS)
    }
}

/** Whether any activity of the app is started (on screen); the 60 s-style polling below runs only then. */
internal object UsageWidgetForeground {
    private val started = MutableStateFlow(0)
    private var registered = false
    val foreground: Flow<Boolean> = started.map { it > 0 }.distinctUntilChanged()

    @Synchronized fun register(context: Context) {
        if (registered) return
        val application = context.applicationContext as? Application ?: return
        registered = true
        application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) { started.update { it + 1 } }
            override fun onActivityStopped(activity: Activity) { started.update { (it - 1).coerceAtLeast(0) } }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }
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
    fun environmentId(): String? = state?.invoke()?.let {
        it.environment?.id?.takeIf { _ -> it.connection == ConnectionStatus.Connected }
    }
}

internal suspend fun usageWidgetsPlaced(context: Context): Boolean {
    val manager = GlanceAppWidgetManager(context)
    return UsageWidgets.all.any { manager.getGlanceIds(it.javaClass).isNotEmpty() }
}

/** Owns only widget reads; errors never enter the app's error state or disconnect its client. */
class UsageWidgetSync(private val context: Context, private val scope: CoroutineScope,
    private val client: TrefoilClient, environments: StateFlow<List<SavedEnvironment>>) {
    private val store = UsageWidgetStore.get(context)
    private val throttle = WidgetFetchThrottle()
    private val liveState = { client.state.value }
    init {
        UsageWidgetLiveConnection.state = liveState
        scope.launch {
            combine(client.state.map { Triple(it.environment?.takeIf { _ -> it.connection == ConnectionStatus.Connected },
                widgetProviders(it.providers), it.canReadUsage) }.distinctUntilChanged(), environments) { projection, saved ->
                projection.first?.let { environment -> Triple(saved.firstOrNull { it.id == environment.id } ?: environment.forStorage(),
                    projection.second, projection.third) }
            }.distinctUntilChanged().collect { projection ->
                if (projection != null) {
                    try {
                        store.update { mergeWidgetSnapshot(it, projection.first, projection.second,
                            System.currentTimeMillis(), widgetRefreshEligible(projection.first, emptyList())) }
                        if (projection.third) scope.launch {
                            try { if (usageWidgetsPlaced(context)) fetch() }
                            catch (e: CancellationException) { throw e }
                            catch (_: Exception) { /* Widget failures are isolated from the app connection. */ }
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { /* A later projection can retry storage. */ }
                }
            }
        }
        UsageWidgetForeground.register(context)
        scope.launch {
            // Only while the app is on screen: in the background the periodic WorkManager job and the connection collector above
            // keep the widget current, so no timer wakes the process there. Each visit checks placement once.
            UsageWidgetForeground.foreground.collectLatest { foreground ->
                if (!foreground) return@collectLatest
                while (true) {
                    // Suspend until a readable connection exists instead of polling for one.
                    client.state.map { it.connection == ConnectionStatus.Connected && it.canReadUsage }.first { it }
                    var wait = WIDGET_UNPLACED_CHECK_MS
                    try {
                        if (refreshWidgetPlacement(context)) {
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
    fun close() { if (UsageWidgetLiveConnection.state === liveState) UsageWidgetLiveConnection.state = null }

    private suspend fun fetch() {
        val state = client.state.value
        val environment = state.environment ?: return
        if (state.connection != ConnectionStatus.Connected || !state.canReadUsage ||
            !throttle.acquire(environment.id, System.currentTimeMillis())) return
        // Ensure the first reports have a snapshot even if the mapping collector is still starting.
        store.update { mergeWidgetSnapshot(it, environment.forStorage(), widgetProviders(state.providers),
            System.currentTimeMillis(), widgetRefreshEligible(environment, emptyList())) }
        var failed = false
        suspend fun read(block: suspend () -> Unit) {
            try { block() } catch (e: CancellationException) { throw e } catch (_: Exception) { failed = true }
        }
        read { client.refreshUsageLimits(automatic = true) }
        for (range in UsageRange.entries) read {
            val provisional = client.usageReport(range, ZoneId.systemDefault().id, false)
            report(provisional)
            if (provisional.refreshing) report(client.usageReport(range, ZoneId.systemDefault().id, true))
        }
        // A completed fetch is the freshness signal: provider check times no longer reach the store (see widgetProviders).
        val now = System.currentTimeMillis()
        store.update { old -> if (old?.environmentId != environment.id) old else old.copy(
            lastError = if (failed) "Could not refresh usage." else null,
            lastErrorAtMillis = if (failed) now else null,
            updatedAtMillis = if (failed) old.updatedAtMillis else now,
            limitsUpdatedAtMillis = if (failed) old.limitsUpdatedAtMillis else now) }
    }
}
