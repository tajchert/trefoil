package com.tajchert.trefoil.widget

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.tajchert.trefoil.AppHttp
import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.session.EnvironmentTokenRenewer
import com.tajchert.trefoil.core.session.T3Client
import com.tajchert.trefoil.core.ssh.SshTunnel
import com.tajchert.trefoil.core.ssh.SshTunnelConnector
import com.tajchert.trefoil.security.DeviceDpopKey
import com.tajchert.trefoil.security.EnvironmentVault
import com.tajchert.trefoil.security.storeRenewedToken
import java.time.ZoneId
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

internal fun widgetPinnedFingerprint(environment: SavedEnvironment, keys: List<SshHostKey>): String? {
    val profile = environment.ssh ?: return null
    return keys.firstOrNull { it.host.equals(profile.host, true) && it.port == profile.port }?.fingerprint?.takeIf { it.isNotBlank() }
        ?: profile.fingerprint.takeIf { it.isNotBlank() }
}

internal fun widgetRefreshEligible(environment: SavedEnvironment, keys: List<SshHostKey>): Boolean {
    if (environment.ssh == null) return true
    val input = environment.sshInput()
    return sshInputValidationError(input) == null && widgetPinnedFingerprint(environment, keys) != null &&
        when (input.authMethod) {
            SshAuthMethod.Password -> input.password.isNotEmpty()
            SshAuthMethod.PrivateKey -> input.privateKey.isNotEmpty()
        }
}

/** Whether the app's own open connection is the one this widget shows, so the worker reads through it instead of a second socket. */
internal fun readsThroughLiveConnection(snapshot: UsageWidgetSnapshot, liveEnvironmentId: String?): Boolean =
    liveEnvironmentId == snapshot.environmentId

/** A periodic run right after a fresh read has nothing to do; a user's refresh never skips. */
internal fun skipWidgetNetwork(snapshot: UsageWidgetSnapshot, periodic: Boolean, now: Long): Boolean =
    periodic && now - snapshot.updatedAtMillis in 0 until WIDGET_FETCH_INTERVAL_MS

class UsageWidgetWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val store = UsageWidgetStore.get(applicationContext)
        var targetId: String? = null
        try {
            val snapshot = store.read() ?: return Result.success()
            targetId = snapshot.environmentId
            val periodic = inputData.getBoolean("periodic", false)
            if (readsThroughLiveConnection(snapshot, UsageWidgetLiveConnection.environmentId())) {
                // The app keeps a connection while backgrounded (keep-alive) and its own foreground loop is off then, so this job
                // is what keeps the widget moving: read through that connection, throttled like the loop (a user refresh forces it).
                UsageWidgetLiveConnection.refresh?.let { refreshLive -> withTimeout(WIDGET_LIVE_FETCH_TIMEOUT_MS) { refreshLive(!periodic) } }
                return Result.success()
            }
            if (skipWidgetNetwork(snapshot, periodic, System.currentTimeMillis())) return Result.success()
            val vault = EnvironmentVault(applicationContext)
            val (environment, keys) = withContext(Dispatchers.IO) {
                vault.read().firstOrNull { it.id == snapshot.environmentId } to vault.readHostKeys()
            }
            if (environment == null) {
                store.update { it?.takeUnless { value -> value.environmentId == snapshot.environmentId } }
                return Result.success()
            }
            if (!widgetRefreshEligible(environment, keys)) {
                store.update { if (it?.environmentId == environment.id) it.copy(backgroundRefresh = false,
                    lastError = "Open Trefoil to refresh this machine.", lastErrorAtMillis = System.currentTimeMillis()) else it }
                return Result.success()
            }
            refresh(environment, keys, store)
        } catch (_: TimeoutCancellationException) {
            store.update { if (it?.environmentId == targetId && it != null) it.copy(lastError = "Usage refresh timed out.",
                lastErrorAtMillis = System.currentTimeMillis()) else it }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            store.update { if (it?.environmentId == targetId && it != null) it.copy(lastError = "Could not refresh usage.",
                lastErrorAtMillis = System.currentTimeMillis()) else it }
        } finally {
            withContext(NonCancellable) { UsageWidgets.updateAll(applicationContext) }
        }
        return Result.success()
    }

    private suspend fun refresh(environment: SavedEnvironment, keys: List<SshHostKey>, store: UsageWidgetStore) = coroutineScope {
        val connectionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        // A renewal made here goes straight to the vault, over the same session's token only.
        val vault = EnvironmentVault(applicationContext)
        val tokens = EnvironmentTokenRenewer(DeviceDpopKey::loadOrCreate, http = AppHttp.client, storeRenewed = { renewed, replaces -> withContext(Dispatchers.IO) {
            // Atomic against the view model's writes: a forgotten or re-paired machine is left alone. True only when the
            // vault holds the renewed token afterwards; anything else keeps the renewer's chain back to the stored token.
            storeRenewedToken(vault, renewed, replaces)
        } })
        val client = T3Client(connectionScope, tokens = tokens, http = AppHttp.client, elapsedMillis = android.os.SystemClock::elapsedRealtime)
        var tunnel: SshTunnel? = null
        try {
            withTimeout(30_000) {
                val endpoint = if (environment.ssh == null) environment else {
                    val opened = SshTunnelConnector().open(environment.sshInput(), widgetPinnedFingerprint(environment, keys))
                    tunnel = opened
                    environment.copy(baseUrl = opened.baseUrl)
                }
                client.connect(endpoint)
                client.state.first { it.connection == ConnectionStatus.Connected || it.connection == ConnectionStatus.Disconnected }
                    .let { check(it.connection == ConnectionStatus.Connected) }
            }
            client.refreshUsageLimits(false)
            // No UI waits on this read, so take the completed report instead of a provisional one.
            val reports = UsageRange.entries.map { client.usageReport(it, ZoneId.systemDefault().id, true) }
            val now = System.currentTimeMillis()
            store.update { old ->
                // A foreground environment switch/forget always wins over this older background read.
                if (old?.environmentId != environment.id || UsageWidgetLiveConnection.environmentId() != null) old else {
                    var next: UsageWidgetSnapshot? = mergeWidgetSnapshot(old, environment, widgetProviders(client.state.value.providers), now, true)
                    reports.forEach { next = mergeWidgetReport(next, it, now) }
                    next?.copy(updatedAtMillis = now, lastError = null, lastErrorAtMillis = null)
                }
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                try { client.disconnect() } finally {
                    client.close()
                    try { tunnel?.close() } finally { connectionScope.cancel() }
                }
            }
        }
    }
}
