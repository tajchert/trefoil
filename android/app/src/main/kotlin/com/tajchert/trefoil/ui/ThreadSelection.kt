/* Bulk action resolution adapted from T3 Code client-runtime `state/threadSelection.ts` (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.session.ThreadWrite
import com.tajchert.trefoil.core.session.ThreadWriteFailure
import com.tajchert.trefoil.core.session.ThreadWriteOutcome
import com.tajchert.trefoil.core.session.canSnoozeThread
import com.tajchert.trefoil.ui.adaptive.TfIconButton
import java.time.Instant

/** Which of the selected threads each bulk button acts on; archived threads take none. */
internal data class BulkSelection(
    val count: Int,
    val settle: List<ThreadSummary>, val unsettle: List<ThreadSummary>,
    val snooze: List<ThreadSummary>, val wake: List<ThreadSummary>,
) {
    /** Settle while anything is unsettled, else Un-settle. */
    val unsettles: Boolean get() = settle.isEmpty() && unsettle.isNotEmpty()
    /** Wake only when every selected thread is snoozed, else Snooze. */
    val wakes: Boolean get() = count > 0 && wake.size == count
}

internal fun bulkSelection(selected: List<ThreadSummary>, now: Instant = Instant.now()): BulkSelection {
    val open = selected.filter { !it.archived && it.archivedAt == null && it.deletedAt == null }
    fun sleeping(thread: ThreadSummary) = runCatching { Instant.parse(thread.snoozedUntil).isAfter(now) }.getOrDefault(false)
    return BulkSelection(
        count = selected.size,
        settle = open.filter { it.settledOverride != "settled" }, unsettle = open.filter { it.settledOverride == "settled" },
        snooze = open.filter { !sleeping(it) && canSnoozeThread(it) }, wake = open.filter(::sleeping),
    )
}

/** One action command per thread. */
internal fun actionWrites(environmentId: String, threads: List<ThreadSummary>, action: ThreadAction, value: String? = null): List<ThreadWrite> =
    threads.map { ThreadWrite.Action(ThreadTarget(environmentId, it.id), action, value) }

/** What a bulk change that did not fully go through reports, one line per thread; null when everything was sent. */
internal fun threadWriteReport(failures: List<ThreadWriteFailure>, titleOf: (String) -> String?): String? {
    if (failures.isEmpty()) return null
    val heading = mapOf(
        ThreadWriteOutcome.Failed to "Not changed",
        ThreadWriteOutcome.Unknown to "May have changed; check before trying again",
        ThreadWriteOutcome.NotSent to "Not sent, the connection ended",
    )
    return failures.groupBy { it.outcome }.entries.sortedBy { it.key }.joinToString("\n\n") { (outcome, rows) ->
        heading.getValue(outcome) + ":\n" + rows.joinToString("\n") { "• " + (titleOf(it.target.threadId)?.takeIf(String::isNotBlank) ?: "Untitled conversation") }
    }
}

/** Which threads of the last bulk or group change did not go through. Nothing is retried. */
@Composable
internal fun ThreadWriteReportDialog(report: String, onDismiss: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Some threads were not updated") },
        text = { Text(report, Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = { TextButton(onClick = onDismiss) { Text("OK") } })
}

/** Replaces the list header while threads are selected. */
@Composable
internal fun ThreadSelectionHeader(count: Int, allSelected: Boolean, compactHeight: Boolean, onClose: () -> Unit, onToggleAll: () -> Unit, more: @Composable () -> Unit) {
    val c = Tf.colors
    Row(Modifier.fillMaxWidth().heightIn(min = if (compactHeight) 48.dp else 64.dp).padding(start = 6.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        TfIconButton(TfIcons.Close, "Cancel selection", onClose, iconSize = 22.dp, tint = c.text, tooltip = "Cancel selection")
        Text("$count selected", Modifier.weight(1f).padding(start = 8.dp).semantics { heading() }, style = MaterialTheme.typography.titleLarge, color = c.text, maxLines = 1)
        TextButton(onClick = onToggleAll) { Text(if (allSelected) "Deselect all" else "Select all") }
        more()
    }
}

/** The selection's overflow: group membership, and the whole row menu when a single thread is selected. */
@Composable
internal fun SelectionMore(
    state: ClientState, chosen: List<ThreadSummary>, groupsWritable: Boolean,
    onAction: (ThreadTarget, ThreadAction, String?) -> Unit, onAddToGroup: () -> Unit, onRemoveFromGroup: () -> Unit,
) {
    val single = chosen.singleOrNull()
    if (single == null && !state.threadGroupsEnabled) return
    var open by remember { mutableStateOf(false) }
    val groupItems: (@Composable ColumnScope.(close: () -> Unit) -> Unit)? = if (!state.threadGroupsEnabled) null else { close ->
        DropdownMenuItem(text = { Text("Add to group…") }, enabled = groupsWritable && chosen.isNotEmpty(), onClick = { close(); onAddToGroup() })
        if (chosen.any { it.group != null }) DropdownMenuItem(text = { Text("Remove from group") }, enabled = groupsWritable, onClick = { close(); onRemoveFromGroup() })
    }
    Box {
        TfIconButton(TfIcons.More, "More selection actions", { open = true }, iconSize = 22.dp, tint = Tf.colors.text, tooltip = "More")
        if (single != null) ThreadActionsDropdown(state, single, onAction, open, { open = it }, leadingItems = groupItems)
        else DropdownMenu(open, { open = false }) { groupItems?.invoke(this) { open = false } }
    }
}

/** The two bulk buttons, where the filter chips were. */
@Composable
internal fun ThreadSelectionActions(selection: BulkSelection, writable: Boolean, configured: Boolean, onSettle: () -> Unit, onSnooze: () -> Unit) {
    val settle = if (selection.unsettles) selection.unsettle else selection.settle
    val snooze = if (selection.wakes) selection.wake else selection.snooze
    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onSettle, Modifier.weight(1f), enabled = writable && settle.isNotEmpty()) {
            Text("${if (selection.unsettles) "Un-settle" else "Settle"} (${settle.size})", maxLines = 1)
        }
        OutlinedButton(onSnooze, Modifier.weight(1f), enabled = configured && snooze.isNotEmpty()) {
            Text("${if (selection.wakes) "Wake" else "Snooze…"} (${snooze.size})", maxLines = 1)
        }
    }
}

/** The selection mark, in the project tile's place. */
@Composable
internal fun SelectionMark(checked: Boolean, size: Dp) {
    val c = Tf.colors
    Box(Modifier.size(size), contentAlignment = Alignment.Center) {
        Box(Modifier.size(24.dp).then(if (checked) Modifier.background(c.accent, CircleShape) else Modifier.border(1.5.dp, c.muted, CircleShape)), contentAlignment = Alignment.Center) {
            if (checked) Icon(TfIcons.Check, null, Modifier.size(16.dp), tint = c.bg)
        }
    }
}
