package com.tajchert.trefoil.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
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
import com.tajchert.trefoil.core.model.ProviderInstance
import com.tajchert.trefoil.ui.adaptive.handPointer
import com.tajchert.trefoil.ui.adaptive.focusRing

/** Severity of a "% left" value; one set of thresholds for the chip and the Limits tab. */
internal enum class LimitSeverity { Critical, Low, Healthy }

/** Mirrors the window bar in UsageScreen: 10% or less is red, 30% or less is amber, otherwise green. */
internal fun limitSeverity(remainingPercent: Int): LimitSeverity = when {
    remainingPercent <= 10 -> LimitSeverity.Critical
    remainingPercent <= 30 -> LimitSeverity.Low
    else -> LimitSeverity.Healthy
}

internal fun LimitSeverity.color(c: TrefoilColors): Color = when (this) {
    LimitSeverity.Critical -> c.red
    LimitSeverity.Low -> c.amber
    LimitSeverity.Healthy -> c.green
}

/**
 * Lowest `remainingPercent` over the account-wide windows of all enabled providers; null when nothing reports a limit.
 * Claude's model-scoped weekly allowances (`seven_day_<model>`, such as Fable) block only their own model, so they
 * would overstate how close the account is to its limit; only the 5h session and overall weekly windows count.
 */
internal fun tightestLimitPercent(providers: List<ProviderInstance>): Int? =
    providers.filter { it.enabled }
        .flatMap { p -> p.usageLimits?.windows.orEmpty().filterNot { isModelScopedWindow(p.driver, it) } }
        .minOfOrNull { it.remainingPercent }

internal fun limitChipDescription(percent: Int?): String =
    if (percent == null) "Limits and usage" else "Limits and usage, lowest limit $percent% left"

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

/** Arcs for the header chip. The pace is taken when the provider list or the order changes, which is when limits refresh. */
@Composable
internal fun rememberLimitArcs(providers: List<ProviderInstance>, order: List<String>): List<LimitArc> =
    remember(providers, order) { limitArcs(providers, order, System.currentTimeMillis()) }

/**
 * Thread-list header entry to Limits & usage: one concentric ring per provider (first is outermost) showing the share
 * left in its pace color, plus the lowest "NN%" when [showNumber] is true. Without limit data it is the gauge icon alone.
 * The touch target is at least 48dp.
 */
@Composable
internal fun LimitChip(arcs: List<LimitArc>, showNumber: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val c = Tf.colors
    val shown = shownLimitArcs(arcs)
    Box(modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).semantics(mergeDescendants = true) { contentDescription = limitArcsDescription(arcs) }
        .focusRing().handPointer().clickable(role = Role.Button, onClick = onClick), contentAlignment = Alignment.Center) {
        Row(Modifier.height(32.dp).background(c.s2, RoundedCornerShape(16.dp)).padding(horizontal = if (shown.isEmpty()) 9.dp else 5.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            if (shown.isEmpty()) Icon(TfIcons.Gauge, null, Modifier.size(18.dp), tint = c.muted)
            else {
                LimitRings(shown.map { it.remainingPercent to it.pace.color(c) })
                val tightest = tightestLimitArc(shown)
                if (showNumber && tightest != null) Text("${tightest.remainingPercent}%", Modifier.padding(end = 4.dp), style = TrefoilType.meta, color = tightest.pace.color(c), maxLines = 1)
            }
        }
    }
}

/** Stroke and gap (dp) per ring count, so one ring is not hair-thin and four still fit with a hole in the middle. */
private fun ringStroke(count: Int) = when (count) { 1 -> 3.5f; 2 -> 3f; 3 -> 2.5f; else -> 2f }
private fun ringGap(count: Int) = if (count <= 2) 1.5f else 1f
private fun ringsSize(count: Int) = when (count) { 1 -> 20; 2 -> 22; else -> 24 }

@Composable
private fun LimitRings(rings: List<Pair<Int, Color>>) {
    val count = rings.size
    Canvas(Modifier.size(ringsSize(count).dp)) {
        val width = ringStroke(count).dp.toPx()
        val step = width + ringGap(count).dp.toPx()
        val stroke = Stroke(width = width, cap = StrokeCap.Round)
        rings.forEachIndexed { index, (percent, color) ->
            val inset = width / 2 + index * step
            val topLeft = Offset(inset, inset)
            val arc = Size(size.width - inset * 2, size.height - inset * 2)
            // An empty ring has only its track to carry the color, so that track is stronger.
            drawArc(color.copy(alpha = if (percent <= 0) 0.5f else 0.24f), 0f, 360f, false, topLeft, arc, style = stroke)
            // A reached limit keeps a dot at 12 o'clock, so the ring still reads as a ring that ran out.
            drawArc(color, -90f, (360f * percent.coerceIn(0, 100) / 100f).coerceAtLeast(0.1f), false, topLeft, arc, style = stroke)
        }
    }
}
