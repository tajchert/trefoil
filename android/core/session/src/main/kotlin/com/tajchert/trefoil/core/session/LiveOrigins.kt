package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.EnvironmentRoute
import com.tajchert.trefoil.core.model.RouteKind
import kotlinx.coroutines.*
import kotlinx.coroutines.selects.select
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl
import java.util.concurrent.ConcurrentHashMap

/** Scheme, host and port: what a connection, and a memory of how it behaved, belongs to. */
internal val HttpUrl.origin: String get() = "$scheme://$host:$port"

/** A request cancelled sooner says nothing about its host: the caller only changed its mind. */
private const val STUCK_AFTER_MS = 1_000L

/**
 * When each origin last answered an HTTP request (T3 `makeLiveFetch.ts`). After a pause the pooled connections to it are
 * often dead without having failed (the phone slept, a NAT or VPN forgot them), and a request over one hangs until its
 * timeout; so a request to an origin that is [stale] drops the idle connections first and then [forget]s what it knew. An
 * address asked for the first time has no connection to distrust, so it leaves those of the others warm. Frames of an open
 * socket don't count: HTTP uses other connections. [nowMillis] must include time asleep.
 */
internal class LiveOrigins(private val nowMillis: () -> Long, private val idleLimitMillis: Long = 20_000) {
    /** Null: its last request failed. */
    private val answeredAt = HashMap<String, Long?>()

    /** An unknown secure origin may share a connection with any known secure one, so the oldest of those decides. */
    @Synchronized fun stale(url: HttpUrl): Boolean {
        val now = nowMillis()
        fun old(origin: String) = answeredAt[origin].let { it == null || now - it > idleLimitMillis }
        return if (url.origin in answeredAt) old(url.origin) else url.isHttps && answeredAt.keys.any { it.startsWith("https:") && old(it) }
    }
    /** Any HTTP status is an answer. */
    @Synchronized fun answered(url: HttpUrl) { answeredAt[url.origin] = nowMillis() }
    /** A plain address that never answered has nothing pooled, so its failure is not kept. */
    @Synchronized fun failed(url: HttpUrl) { if (url.isHttps || url.origin in answeredAt) answeredAt[url.origin] = null }
    /** The caller stopped waiting for a request sent at [startedAt]: a failure once it was stuck, unless the host answered another one since. */
    @Synchronized fun cancelled(url: HttpUrl, startedAt: Long) {
        if (nowMillis() - startedAt >= STUCK_AFTER_MS && (answeredAt[url.origin] ?: Long.MIN_VALUE) < startedAt) failed(url)
    }
    /** The idle connections are gone, and with them what was known about them. */
    @Synchronized fun forget() = answeredAt.clear()
}

/**
 * Routes that did not answer when last asked (T3 `silentRouteIds`), such as the home address away from home: a connect gives
 * them only a short head start before it takes a worse one. In memory only, and forgotten when the network changes.
 */
internal class SilentRoutes {
    private val silent = ConcurrentHashMap.newKeySet<Pair<String, String>>()
    /** An SSH tunnel's address is new each time, so it is never kept. */
    fun add(environmentId: String, route: EnvironmentRoute) { if (route.kind != RouteKind.Ssh) silent += environmentId to route.baseUrl }
    fun remove(environmentId: String, route: EnvironmentRoute) { silent -= environmentId to route.baseUrl }
    fun contains(environmentId: String, route: EnvironmentRoute): Boolean = (environmentId to route.baseUrl) in silent
    fun clear() = silent.clear()
}

/**
 * Whether the address reaches the same machine on every network (T3 `routeKeepsItsHost`): TLS proves who answers, and
 * loopback cannot move. Any other plain HTTP address, a tailnet one too, can belong to another machine after a switch.
 */
internal val HttpUrl.keepsItsHost: Boolean get() = isHttps || host in setOf("localhost", "127.0.0.1", "::1")

/**
 * Descriptors that a host check just read and found to be the saved machine's (T3 `rememberCheckedDescriptor` and
 * `AttemptDescriptor`), so the connect the check leads to skips a round trip. The descriptor decides where the credential
 * goes, so one is kept only for an address that [keepsItsHost], for its environment and exact origin, for one connect, for
 * [limitMillis], and never past a network change. [nowMillis] must include time asleep.
 */
internal class CheckedDescriptors(private val nowMillis: () -> Long, private val limitMillis: Long = 1_000) {
    class Checked(val descriptor: JsonObject, val network: Long, val at: Long)
    private val checked = HashMap<Pair<String, String>, Checked>()
    /** Counts network changes; read before the request whose answer goes to [remember]. */
    @get:Synchronized var network = 0L
        private set

    /** Every check replaces what an older one left; [descriptor] is null when it failed or another machine answered. */
    @Synchronized fun remember(environmentId: String, base: HttpUrl, descriptor: JsonObject?, network: Long) {
        // Asked on a network the phone has left: it says nothing about this one.
        if (network != this.network) return
        val key = environmentId to base.origin
        if (descriptor == null || !base.keepsItsHost) checked -= key
        else checked[key] = Checked(descriptor, network, nowMillis())
    }
    @Synchronized fun take(environmentId: String, base: HttpUrl): Checked? = checked.remove(environmentId to base.origin)?.takeIf(::holds)
    @Synchronized fun holds(check: Checked): Boolean = check.network == network && nowMillis() - check.at in 0..limitMillis
    @Synchronized fun networkChanged() { network++; checked.clear() }
}

/**
 * Runs [request], and once more beside it when it has not ended after [delayMillis] (T3 `hedgeIdempotentRequest`): a connection
 * swallowed just after waking never answers, while a second one does. The first success wins and the other is cancelled; it
 * fails only when both did. A failure before the delay is reported at once. Only for requests that are safe to repeat and
 * carry no credential.
 */
internal suspend fun <T> hedged(delayMillis: Long = 2_000, request: suspend () -> T): T = coroutineScope {
    suspend fun attempt(): Result<T> = try { Result.success(request()) } catch (error: CancellationException) { throw error } catch (error: Exception) { Result.failure(error) }
    val first = async { attempt() }
    withTimeoutOrNull(delayMillis) { first.join() }
    if (first.isCompleted) return@coroutineScope first.await().getOrThrow()
    val second = async { attempt() }
    try {
        val (ended, other) = select { first.onAwait { it to second }; second.onAwait { it to first } }
        (if (ended.isSuccess) ended else other.await().takeIf { it.isSuccess } ?: ended).getOrThrow()
    } finally { first.cancel(); second.cancel() }
}
