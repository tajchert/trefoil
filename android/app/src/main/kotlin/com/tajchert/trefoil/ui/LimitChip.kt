package com.tajchert.trefoil.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.tajchert.trefoil.core.model.ProviderInstance
import com.tajchert.trefoil.ui.adaptive.handPointer
import com.tajchert.trefoil.ui.adaptive.focusRing
import kotlinx.coroutines.delay

/** The header indicator draws at most this many rings; more would not stay apart at 24dp. */
internal const val MaxLimitRings = 4

/** The rings on screen: the first [MaxLimitRings] arcs in the user's order. */
internal fun shownLimitArcs(arcs: List<LimitArc>): List<LimitArc> = arcs.take(MaxLimitRings)

/** The arc whose number the chip shows: the least left; equal shares go to the outer ring. */
internal fun tightestLimitArc(arcs: List<LimitArc>): LimitArc? = shownLimitArcs(arcs).minByOrNull { it.remainingPercent }

/** "Claude 10% left, too fast; Codex 40% left, on pace"; null without arcs. */
internal fun limitArcsSummary(arcs: List<LimitArc>): String? = shownLimitArcs(arcs).takeIf { it.isNotEmpty() }?.joinToString("; ") { arc ->
    if (arc.pace == LimitPace.Reached) "${arc.label} ${limitPaceLabel(arc.pace)}"
    else "${arc.label} ${arc.remainingPercent}% left, ${limitPaceLabel(arc.pace)}"
}

internal fun limitArcsDescription(arcs: List<LimitArc>): String = limitArcsSummary(arcs)?.let { "Limits and usage, $it" } ?: "Limits and usage"

internal fun limitArcsTooltip(arcs: List<LimitArc>): String = limitArcsSummary(arcs)?.let { "Limits & usage · $it" } ?: "Limits & usage"

/** How often the pace and the chosen window are taken again while the screen is visible. */
private const val LimitArcsRefreshMillis = 60_000L

/**
 * Arcs for the limit indicators. They are taken again when the provider list or the order changes and once a minute
 * while the screen is started, so a pace color does not go stale and a window that has reset gives way to the next one.
 * An unchanged result keeps its list instance, so the indicators skip recomposition.
 */
@Composable
internal fun rememberLimitArcs(providers: List<ProviderInstance>, order: List<String>): List<LimitArc> {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var tick by remember { mutableLongStateOf(0L) }
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) { tick++; delay(LimitArcsRefreshMillis) }
        }
    }
    val fixedClock = LocalFixedClock.current
    val arcs = remember(providers, order, tick, fixedClock) { limitArcs(providers, order, fixedClock ?: System.currentTimeMillis()) }
    val kept = remember { arrayOf(arcs) }
    if (kept[0] != arcs) kept[0] = arcs
    return kept[0]
}

/** One ring as drawn: the share left and its pace color. */
@Immutable
private data class LimitRing(val percent: Int, val color: Color)

/**
 * Thread-list header entry to Limits & usage: one concentric ring per provider (first is outermost) showing the share
 * left in its pace color, plus the lowest "NN%" when [showNumber] is true. Without limit data it is the gauge icon alone.
 * The touch target is at least 48dp.
 */
@Composable
internal fun LimitChip(arcs: List<LimitArc>, showNumber: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val c = Tf.colors
    val shown = remember(arcs) { shownLimitArcs(arcs) }
    val description = remember(arcs) { limitArcsDescription(arcs) }
    Box(modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).semantics(mergeDescendants = true) { contentDescription = description }
        .focusRing().handPointer().clickable(role = Role.Button, onClick = onClick), contentAlignment = Alignment.Center) {
        Row(Modifier.height(32.dp).background(c.s2, RoundedCornerShape(16.dp)).padding(horizontal = if (shown.isEmpty()) 9.dp else 5.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            if (shown.isEmpty()) Icon(TfIcons.Gauge, null, Modifier.size(18.dp), tint = c.muted)
            else {
                LimitRings(remember(shown, c) { shown.map { LimitRing(it.remainingPercent, it.pace.color(c)) } })
                val tightest = remember(shown) { tightestLimitArc(shown) }
                if (showNumber && tightest != null) Text("${tightest.remainingPercent}%", Modifier.padding(end = 4.dp), style = TrefoilType.meta, color = tightest.pace.color(c), maxLines = 1)
            }
        }
    }
}

/** Stroke and gap (dp) per ring count, so one ring is not hair-thin and four still fit with a hole in the middle. */
private fun ringStroke(count: Int) = when (count) { 1 -> 3.5f; 2 -> 3f; 3 -> 2.5f; else -> 2f }
private fun ringGap(count: Int) = if (count <= 2) 1.5f else 1f
private fun ringsSize(count: Int) = when (count) { 1 -> 20; 2 -> 22; else -> 24 }

/**
 * Degrees to draw for a round-capped arc that should look [sweep] degrees long: each cap adds [capDegrees] past its end,
 * which on a tight inner ring is a large part of the circle. Null when the share is too small to hold two caps.
 */
internal fun roundCapSweep(sweep: Float, capDegrees: Float): Float? = when {
    sweep >= 360f -> 360f
    sweep - 2 * capDegrees > 0f -> sweep - 2 * capDegrees
    else -> null
}

@Composable
private fun LimitRings(rings: List<LimitRing>) {
    val count = rings.size
    Canvas(Modifier.size(ringsSize(count).dp)) {
        val width = ringStroke(count).dp.toPx()
        val step = width + ringGap(count).dp.toPx()
        val round = Stroke(width = width, cap = StrokeCap.Round)
        rings.forEachIndexed { index, (percent, color) ->
            val inset = width / 2 + index * step
            val topLeft = Offset(inset, inset)
            val arc = Size(size.width - inset * 2, size.height - inset * 2)
            // An empty ring has only its track to carry the color, so that track is stronger.
            drawArc(color.copy(alpha = if (percent <= 0) 0.5f else 0.24f), 0f, 360f, false, topLeft, arc, style = round)
            val sweep = 360f * percent.coerceIn(0, 100) / 100f
            val cap = Math.toDegrees((width / 2 / (arc.width / 2)).toDouble()).toFloat()
            val capped = roundCapSweep(sweep, cap)
            when {
                // A reached limit keeps a dot at 12 o'clock, so the ring still reads as a ring that ran out.
                percent <= 0 -> drawArc(color, -90f, 0.1f, false, topLeft, arc, style = round)
                // The caps are part of the length, so the arc starts and ends where the share does.
                capped != null -> drawArc(color, if (capped >= 360f) -90f else -90f + cap, capped, false, topLeft, arc, style = round)
                // Too short for two round caps: a flat sliver of the true length.
                else -> drawArc(color, -90f, sweep, false, topLeft, arc, style = Stroke(width = width, cap = StrokeCap.Butt))
            }
        }
    }
}
