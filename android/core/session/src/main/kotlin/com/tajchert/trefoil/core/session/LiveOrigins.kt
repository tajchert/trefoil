package com.tajchert.trefoil.core.session

import kotlinx.coroutines.*
import kotlinx.coroutines.selects.select
import okhttp3.HttpUrl
import java.util.concurrent.ConcurrentHashMap

/** Scheme, host and port: what a connection, and a memory of how it behaved, belongs to. */
internal val HttpUrl.origin: String get() = "$scheme://$host:$port"

/**
 * When each origin last answered an HTTP request (T3 `liveFetch.ts`, 10004e982c). After a pause the pooled connections to it
 * are often dead without having failed (the phone slept, a NAT or VPN forgot them), and a request over one hangs until its
 * timeout; so a request to an origin that has been [stale] for [idleLimitMillis] starts on a new connection. Frames of an open
 * socket don't count: HTTP uses other connections. [nowMillis] must include time asleep.
 */
internal class LiveOrigins(private val nowMillis: () -> Long, private val idleLimitMillis: Long = 20_000) {
    private val answeredAt = ConcurrentHashMap<String, Long>()

    fun stale(url: HttpUrl): Boolean = answeredAt[url.origin]?.let { nowMillis() - it > idleLimitMillis } ?: true
    /** Any HTTP status is an answer. */
    fun answered(url: HttpUrl) { answeredAt[url.origin] = nowMillis() }
    fun failed(url: HttpUrl) { answeredAt.remove(url.origin) }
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
