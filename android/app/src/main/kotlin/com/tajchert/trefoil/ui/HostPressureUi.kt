/* Presentation adapted from T3 Code mobile `HostPressurePill.tsx` and `ThreadHostPressureIcon.tsx` (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.ui.adaptive.focusRing
import com.tajchert.trefoil.ui.adaptive.handPointer
import java.util.Locale

/* ---------- Copy ---------- */

/** One title per kind; CPU and storage stalls share "overloaded" (T3 `kindTitle`). */
internal fun hostPressureTitle(kind: HostPressureKind): String = when (kind) {
    HostPressureKind.Memory -> "Memory is slowing agents down"
    HostPressureKind.Disk -> "Almost out of disk space"
    HostPressureKind.Cpu, HostPressureKind.Io -> "Machine overloaded"
}

/** T3 `kindExplanation`; the disk text leaves out the free space when the host did not report it. */
internal fun hostPressureExplanation(kind: HostPressureKind, pressure: HostPressure?): String = when (kind) {
    HostPressureKind.Memory -> "Agents keep waiting while the system frees up memory, so they may stop responding. Stopping the largest agent helps the rest."
    HostPressureKind.Disk -> pressure?.diskFreeBytes?.let { "${formatHostBytes(it)} left where T3 Code keeps its data and worktrees. Agents fail once it is full. Remove worktrees you no longer need." }
        ?: "Agents fail once the disk is full. Remove worktrees you no longer need."
    HostPressureKind.Cpu -> "Work waits for a free CPU most of the time, so agents and builds run slowly."
    HostPressureKind.Io -> "Work waits on disk reads and writes most of the time, so agents run slowly."
}

/** Memory or cores, whichever the server ranked the agents by (T3 `hostPressureAgentUsage`). */
internal fun hostPressureAgentUsage(agent: HostPressureAgent, rankedBy: HostPressureKind): String {
    val cores = agent.cpuCores
    if (rankedBy != HostPressureKind.Cpu || cores == null) return formatHostBytes(agent.memoryBytes)
    val text = trimmedNumber(cores)
    return if (cores == 1.0) "$text core" else "$text cores"
}

/** The row icon's text for a thread whose [agent] is among the heaviest while memory or CPU is severe. */
internal fun hostPressureThreadNote(pressure: HostPressure, agent: HostPressureAgent): String {
    val usage = hostPressureAgentUsage(agent, pressure.ranking)
    return if (pressure.ranking == HostPressureKind.Memory) "Using $usage while memory is slowing agents down. Stopping it helps the rest."
    else "Using $usage while this machine is overloaded. Stopping it helps the rest."
}

private fun trimmedNumber(value: Double): String = String.format(Locale.ROOT, "%.1f", value).removeSuffix(".0")

/**
 * Binary units like T3 mobile's `formatBytes`: "512 MB", "1.5 GB". The unit is chosen after rounding, so a size just under the
 * next unit reads "1 MB", never "1024 KB".
 */
internal fun formatHostBytes(bytes: Long): String {
    val units = listOf("B", "KB", "MB", "GB", "TB")
    var value = bytes.coerceAtLeast(0).toDouble()
    var unit = 0
    while (unit < units.lastIndex && (if (unit == 0) value >= 1024 else trimmedNumber(value).toDouble() >= 1024)) { value /= 1024; unit++ }
    return if (unit == 0) "${value.toLong()} B" else "${trimmedNumber(value)} ${units[unit]}"
}

/* ---------- Pill ---------- */

/** Dismissals survive rotation and process recreation of the open screen, not the app: they are not a stored preference. */
@Composable
internal fun rememberHostPressureDismissals(key: Any?): MutableState<List<HostPressureDismissal>> = rememberSaveable(key, saver = listSaver(
    save = { state: MutableState<List<HostPressureDismissal>> -> state.value.map { "${it.kind.name}|${it.since ?: ""}|${it.until ?: ""}" } },
    restore = { saved ->
        mutableStateOf(saved.mapNotNull { entry ->
            val parts = entry.split('|')
            val kind = HostPressureKind.entries.firstOrNull { it.name == parts.getOrNull(0) } ?: return@mapNotNull null
            HostPressureDismissal(kind, parts.getOrNull(1)?.toLongOrNull(), parts.getOrNull(2)?.toLongOrNull())
        })
    })) { mutableStateOf(emptyList()) }

/**
 * Bottom-of-list warning while the connected machine is under severe pressure. Only severe pressure earns it (a machine
 * that is merely busy is working as intended), and only live state: nothing shows without a connection, since the last
 * sample of a dropped one is stale. Hiding covers one episode (`severeSince`), or an hour where the server sends none.
 */
@Composable
internal fun HostPressureHost(state: ClientState, now: Long, onOpenThread: (String) -> Unit, modifier: Modifier = Modifier) {
    val pressure = state.hostPressure?.takeIf { state.connection == ConnectionStatus.Connected } ?: return
    var dismissals by rememberHostPressureDismissals(state.environment?.id)
    val kinds = shownHostPressureKinds(dismissals, pressure, now)
    if (kinds.isEmpty()) return
    HostPressurePill(pressure, kinds, state.threads, onHide = { dismissals = hideHostPressure(dismissals, pressure, kinds, now) },
        onOpenThread = onOpenThread, modifier = modifier)
}

@Composable
internal fun HostPressurePill(pressure: HostPressure, kinds: List<HostPressureKind>, threads: List<ThreadSummary>, onHide: () -> Unit,
                              onOpenThread: (String) -> Unit, modifier: Modifier = Modifier, startExpanded: Boolean = false) {
    val c = Tf.colors
    val shape = RoundedCornerShape(16.dp)
    var expanded by rememberSaveable { mutableStateOf(startExpanded) }
    val title = hostPressureTitle(kinds.first())
    Surface(modifier, shape = shape, color = c.s1, border = BorderStroke(1.dp, c.amber.copy(alpha = .5f)), shadowElevation = 4.dp) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth().focusRing(shape).handPointer()
                .clickable(role = Role.Button, onClickLabel = if (expanded) "Collapse warning" else "Show details") { expanded = !expanded }
                .semantics { contentDescription = title },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(TfIcons.Alert, null, Modifier.size(18.dp), tint = c.amber)
                Text(title, Modifier.weight(1f), style = TrefoilType.meta, color = c.text, maxLines = if (expanded) 3 else 1, overflow = TextOverflow.Ellipsis)
            }
            if (expanded) Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                kinds.forEachIndexed { index, kind ->
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        // Overload covers both CPU and storage stalls, which share one title.
                        if (kinds.size > 1 && (index == 0 || hostPressureTitle(kinds[index - 1]) != hostPressureTitle(kind)))
                            Text(hostPressureTitle(kind), style = TrefoilType.meta, color = c.text)
                        Text(hostPressureExplanation(kind, pressure), style = TrefoilType.preview, color = c.muted)
                    }
                }
                pressure.heaviestAgents.forEachIndexed { index, agent ->
                    val thread = agent.threadId?.let { id -> threads.firstOrNull { it.id == id } }
                    HostPressureAgentRow(agent, thread, pressure.ranking, index) { thread?.let { onOpenThread(it.id) } }
                }
                Text("Hide notice", style = TrefoilType.section, color = c.muted)
                Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                    HideOption(if (canHideHostPressureUntilClear(pressure)) "Until it clears" else "For 1 hour", onHide)
                }
            }
        }
    }
}

@Composable
private fun HostPressureAgentRow(agent: HostPressureAgent, thread: ThreadSummary?, rankedBy: HostPressureKind, index: Int, onOpen: () -> Unit) {
    val c = Tf.colors
    val name = thread?.title?.ifBlank { null } ?: if (agent.threadId == null) "${agent.agent} (shared)" else agent.agent
    val usage = hostPressureAgentUsage(agent, rankedBy)
    Row(Modifier.fillMaxWidth().then(if (thread != null) Modifier.focusRing().handPointer().clickable(role = Role.Button, onClickLabel = "Open thread", onClick = onOpen) else Modifier)
        .padding(vertical = 4.dp).semantics(mergeDescendants = true) { contentDescription = "${index + 1}. $name, $usage" },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("${index + 1}", style = TrefoilType.meta, color = c.muted)
        Text(name, Modifier.weight(1f), style = TrefoilType.preview, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(usage, style = TrefoilType.mono, color = c.muted, maxLines = 1)
    }
}

@Composable
private fun HideOption(label: String, onClick: () -> Unit) {
    val c = Tf.colors
    Text(label, Modifier.focusRing().handPointer().clickable(role = Role.Button, onClick = onClick).padding(vertical = 8.dp), style = TrefoilType.meta, color = c.accent)
}

/* ---------- Row icon ---------- */

/** Marks a thread whose agent is among the heaviest while memory or CPU is severe; null when it is not. */
internal fun hostPressureThreadNote(state: ClientState, thread: ThreadSummary): String? {
    if (state.connection != ConnectionStatus.Connected) return null
    val pressure = state.hostPressure ?: return null
    val agent = pressure.culprit(thread.id) ?: return null
    return hostPressureThreadNote(pressure, agent)
}

@Composable
internal fun HostPressureRowIcon(note: String, modifier: Modifier = Modifier) {
    Icon(TfIcons.Alert, note, modifier.size(16.dp), tint = Tf.colors.amber)
}
