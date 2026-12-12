package com.tajchert.trefoil.ui

import androidx.compose.ui.graphics.Color
import com.tajchert.trefoil.core.model.ProviderInstance
import com.tajchert.trefoil.core.model.UsageLimitWindow
import kotlinx.serialization.json.Json

/** How fast a limit window is being used up; the color of its arc. */
internal enum class LimitPace { OnPace, TooFast, Reached }

/** One ring of the thread-list limit indicator: the tightest window of one provider. */
internal data class LimitArc(val instanceId: String, val driver: String, val label: String, val window: UsageLimitWindow, val pace: LimitPace) {
    val remainingPercent: Int get() = window.remainingPercent
}

/**
 * Without a reset time or duration the pace is unknown, and only the share left (30% or less) can warn. In the first
 * [PaceTrustElapsedShare] of a window a little use already reads as ahead of pace, so the share left decides there too.
 */
internal fun limitPace(window: UsageLimitWindow, now: Long): LimitPace {
    if (window.remainingPercent == 0) return LimitPace.Reached
    val trusted = usageElapsedShare(window, now)?.takeIf { it >= PaceTrustElapsedShare }?.let { usagePace(window, now) }
    val tooFast = trusted?.let { it == "ahead of pace" } ?: (window.remainingPercent <= 30)
    return if (tooFast) LimitPace.TooFast else LimitPace.OnPace
}

private const val PaceTrustElapsedShare = 0.1

internal fun LimitPace.color(c: TrefoilColors): Color = when (this) {
    LimitPace.OnPace -> c.green
    LimitPace.TooFast -> c.amber
    LimitPace.Reached -> c.red
}

internal fun limitPaceLabel(pace: LimitPace): String = when (pace) {
    LimitPace.OnPace -> "on pace"
    LimitPace.TooFast -> "too fast"
    LimitPace.Reached -> "limit reached"
}

// Mirrors T3 `windowLimitsModel` in apps/server/src/provider/claudeUsageLimits.ts (MIT; see protocol/T3-LICENSE.txt).
internal fun isModelScopedWindow(driver: String, window: UsageLimitWindow): Boolean =
    driver == "claudeAgent" && window.id.startsWith("seven_day_")

/**
 * The account-wide window with the least left (5h or weekly, whichever is closer to running out); null for a disabled
 * provider or one without such a window. Windows that already reset are stale, so they only count when all have.
 */
internal fun providerLimitArc(provider: ProviderInstance, now: Long): LimitArc? {
    if (!provider.enabled) return null
    val candidates = provider.usageLimits?.windows.orEmpty()
        .filter { it.usedPercent.isFinite() && !isModelScopedWindow(provider.driver, it) }
    val current = candidates.filter { window -> resetMillis(window)?.let { it >= now } ?: true }
    // Equal shares go to the shorter window, then to server order.
    val window = current.ifEmpty { candidates }
        .minWithOrNull(compareBy<UsageLimitWindow> { it.remainingPercent }.thenBy { it.windowDurationMins ?: Int.MAX_VALUE })
        ?: return null
    return LimitArc(provider.instanceId, provider.driver, providerDisplayName(provider), window, limitPace(window, now))
}

/** Providers that report limits: those named in [order] first, the rest in server order. */
internal fun orderLimitProviders(providers: List<ProviderInstance>, order: List<String>): List<ProviderInstance> {
    val rank = order.distinct().withIndex().associate { it.value to it.index }
    return providers.filter { it.enabled && it.usageLimits != null }.sortedBy { rank[it.instanceId] ?: Int.MAX_VALUE }
}

/** Arcs in the user's order; index 0 is the outermost ring. */
internal fun limitArcs(providers: List<ProviderInstance>, order: List<String>, now: Long): List<LimitArc> =
    orderLimitProviders(providers, order).mapNotNull { providerLimitArc(it, now) }

/**
 * The order to save after dragging `visibleIds[from]` to index [to]. Saved ids that are not on screen (providers of
 * another machine) are kept after the visible ones. An index out of range moves nothing.
 */
internal fun moveLimitOrder(saved: List<String>, visibleIds: List<String>, from: Int, to: Int): List<String> {
    val moved = visibleIds.toMutableList()
    if (from in moved.indices && to in moved.indices) moved.add(to, moved.removeAt(from))
    return (moved + saved).distinct()
}

internal fun encodeLimitOrder(ids: List<String>): String = Json.encodeToString(ids)

/** Nothing saved or a corrupt value reads as no custom order. */
internal fun decodeLimitOrder(stored: String?): List<String> =
    if (stored == null) emptyList() else runCatching { Json.decodeFromString<List<String>>(stored) }.getOrDefault(emptyList())
