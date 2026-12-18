/* Thread references and action semantics adapted from T3 Code mobile (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.ui

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.session.INDEFINITE_SNOOZE_UNTIL
import com.tajchert.trefoil.core.session.canSnoozeThread
import com.tajchert.trefoil.ui.adaptive.TfIconButton
import java.net.URLEncoder
import java.time.*

internal fun threadCopyReference(target: ThreadTarget): String {
    fun segment(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20").replace(".", "%2E").replace("*", "%2A")
    return "https://app.t3.codes/threads/${segment(target.environmentId)}/${segment(target.threadId)}"
}

internal fun selectedThreadActionsVisible(wide: Boolean, showThread: Boolean, draft: ThreadDraft?, threadId: String?): Boolean =
    (wide || showThread) && draft == null && threadId != null

/** Settling the open thread from its header returns a single-pane layout to the thread list; two panes already show it. */
internal fun settleLeavesConversation(action: ThreadAction, twoPane: Boolean): Boolean = action == ThreadAction.Settle && !twoPane

/** Threads can be written at all: a live, idle connection that may operate them. */
internal fun threadsWritable(state: ClientState): Boolean =
    state.canWriteThreads && state.connection == ConnectionStatus.Connected && !state.busy

internal fun threadRowWritable(state: ClientState, thread: ThreadSummary): Boolean =
    threadsWritable(state) && thread.deletedAt == null && !thread.archived && thread.archivedAt == null

/** Overflow button for a thread (conversation header). List rows open [ThreadActionsDropdown] on long-press instead. */
@Composable
internal fun ThreadActionsMenu(
    state: ClientState, thread: ThreadSummary, onOpenAgents: (() -> Unit)? = null, onOpenChanges: (() -> Unit)? = null,
    /** Items the shell demotes from a narrow conversation header, shown first; call `close` before acting. */
    leadingItems: (@Composable ColumnScope.(close: () -> Unit) -> Unit)? = null,
    /** Opens "Continue on another machine"; null hides the item (the thread cannot be moved from here now). */
    onContinueElsewhere: (() -> Unit)? = null,
    /** Opens "Change project" (`threads.moveWorkspace`); null hides the item (unsupported, not writable now, or the thread is not eligible). */
    onChangeProject: (() -> Unit)? = null,
    /** Opens the workspace Files browser; null hides the item (no workspace root, or the browser is unavailable). */
    onOpenFiles: (() -> Unit)? = null,
    onAction: (ThreadTarget, ThreadAction, String?) -> Unit,
) {
    val environmentId = state.environment?.id ?: return
    key(environmentId, thread.id) {
        var open by remember { mutableStateOf(false) }
        Box {
            TfIconButton(TfIcons.More, "Thread actions for ${thread.title}", { open = true }, iconSize = 22.dp, tooltip = "Thread actions")
            ThreadActionsDropdown(state, thread, onAction, open, { open = it }, onOpenAgents = onOpenAgents, onOpenChanges = onOpenChanges, leadingItems = leadingItems, onContinueElsewhere = onContinueElsewhere, onChangeProject = onChangeProject, onOpenFiles = onOpenFiles)
        }
    }
}

/** Thread action menu plus its rename/snooze dialogs, anchored to the caller's enclosing Box. */
@Composable
internal fun ThreadActionsDropdown(
    state: ClientState, thread: ThreadSummary, onAction: (ThreadTarget, ThreadAction, String?) -> Unit,
    expanded: Boolean, onExpandedChange: (Boolean) -> Unit, offset: DpOffset = DpOffset.Zero,
    /** Opens the Agents sheet; null hides the item (no agents in the selected thread). */
    onOpenAgents: (() -> Unit)? = null,
    /** Opens the Changes screen; null hides the item (the selected thread has no checkpoints). */
    onOpenChanges: (() -> Unit)? = null,
    leadingItems: (@Composable ColumnScope.(close: () -> Unit) -> Unit)? = null,
    onContinueElsewhere: (() -> Unit)? = null,
    onChangeProject: (() -> Unit)? = null,
    onOpenFiles: (() -> Unit)? = null,
) {
    val environmentId = state.environment?.id ?: return
    val target = ThreadTarget(environmentId, thread.id)
    key(target) {
        var rename by rememberSaveable { mutableStateOf(false) }
        var title by rememberSaveable(thread.title) { mutableStateOf(thread.title) }
        var snooze by rememberSaveable { mutableStateOf(false) }
        val clipboard = LocalClipboardManager.current
        val writable = threadRowWritable(state, thread)
        val configured = writable && state.threadActionsConfigured
        fun close() = onExpandedChange(false)
        fun act(action: ThreadAction, value: String? = null) { close(); onAction(target, action, value) }
        DropdownMenu(expanded, { close() }, offset = offset) {
            if (leadingItems != null) { leadingItems { close() }; HorizontalDivider() }
            if (onOpenAgents != null) {
                DropdownMenuItem(text = { Text("Agents") }, leadingIcon = { Icon(TfIcons.Agents, null, Modifier.size(18.dp)) }, onClick = { close(); onOpenAgents() })
            }
            if (onOpenChanges != null) {
                DropdownMenuItem(text = { Text("Changes") }, leadingIcon = { Icon(TfIcons.Changes, null, Modifier.size(18.dp)) }, onClick = { close(); onOpenChanges() })
            }
            if (onOpenFiles != null) {
                DropdownMenuItem(text = { Text("Files") }, leadingIcon = { Icon(TfIcons.Folder, null, Modifier.size(18.dp)) }, onClick = { close(); onOpenFiles() })
            }
            if (onContinueElsewhere != null) {
                DropdownMenuItem(text = { Text("Continue on another machine…") }, leadingIcon = { Icon(TfIcons.Laptop, null, Modifier.size(18.dp)) }, onClick = { close(); onContinueElsewhere() })
            }
            if (onChangeProject != null) {
                DropdownMenuItem(text = { Text("Change project…") }, leadingIcon = { Icon(TfIcons.File, null, Modifier.size(18.dp)) }, onClick = { close(); onChangeProject() })
            }
            if (onOpenAgents != null || onOpenChanges != null || onOpenFiles != null || onContinueElsewhere != null || onChangeProject != null) HorizontalDivider()
            DropdownMenuItem(text = { Text(if (thread.settledOverride == "settled") "Un-settle" else "Settle") }, enabled = writable,
                onClick = { act(if (thread.settledOverride == "settled") ThreadAction.Unsettle else ThreadAction.Settle) })
            DropdownMenuItem(text = { Text(if (thread.pinnedAt != null) "Unpin" else "Pin") }, enabled = configured,
                onClick = { act(if (thread.pinnedAt != null) ThreadAction.Unpin else ThreadAction.Pin) })
            DropdownMenuItem(text = { Text("Rename") }, enabled = writable, onClick = { close(); rename = true })
            val sleeping = runCatching { Instant.parse(thread.snoozedUntil).isAfter(Instant.now()) }.getOrDefault(false)
            DropdownMenuItem(text = { Text(if (sleeping) "Wake" else "Snooze…") }, enabled = configured && (sleeping || canSnoozeThread(thread)),
                onClick = { if (sleeping) act(ThreadAction.Wake) else { close(); snooze = true } })
            if (thread.canMarkUnread()) DropdownMenuItem(text = { Text("Mark unread") }, enabled = writable, onClick = { act(ThreadAction.MarkUnread) })
            HorizontalDivider()
            DropdownMenuItem(text = { Text("Copy thread") }, onClick = { clipboard.setText(AnnotatedString(threadCopyReference(target))); close() })
            DropdownMenuItem(text = { Text("Copy thread ID") }, onClick = { clipboard.setText(AnnotatedString(target.threadId)); close() })
        }
        if (rename) RenameThreadDialog(title, { title = it }, enabled = writable, onDismiss = { rename = false }) { rename = false; act(ThreadAction.Rename, title) }
        if (snooze) SnoozeDialog("Snooze thread", enabled = configured, onDismiss = { snooze = false }) { until -> act(ThreadAction.Snooze, until) }
    }
}

@Composable
internal fun RenameThreadDialog(title: String, onTitleChange: (String) -> Unit, enabled: Boolean, onDismiss: () -> Unit, onSave: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Rename thread") }, text = {
        OutlinedTextField(title, onTitleChange, label = { Text("Title") }, singleLine = true)
    }, confirmButton = { TextButton(enabled = enabled && title.isNotBlank(), onClick = onSave) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}

/** Snooze presets, indefinitely or a picked date and time; [onSnooze] receives the instant after [onDismiss]. */
@Composable
internal fun SnoozeDialog(heading: String, enabled: Boolean, onDismiss: () -> Unit, onSnooze: (String) -> Unit) {
    val context = LocalContext.current
    fun choose(until: String) { onDismiss(); onSnooze(until) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(heading) }, text = {
        Column {
            listOf("For one hour" to ZonedDateTime.now().plusHours(1), "Tomorrow at 9 AM" to LocalDate.now().plusDays(1).atTime(9, 0).atZone(ZoneId.systemDefault()), "In one week" to ZonedDateTime.now().plusWeeks(1)).forEach { (label, time) ->
                TextButton(enabled = enabled, onClick = { choose(time.toInstant().toString()) }) { Text(label) }
            }
            TextButton(enabled = enabled, onClick = { choose(INDEFINITE_SNOOZE_UNTIL) }) { Text("Indefinitely") }
            TextButton(enabled = enabled, onClick = {
                onDismiss()
                val now = LocalDateTime.now()
                DatePickerDialog(context, { _, year, month, day ->
                    TimePickerDialog(context, { _, hour, minute ->
                        val time = LocalDate.of(year, month + 1, day).atTime(hour, minute).atZone(ZoneId.systemDefault()).toInstant()
                        onSnooze(time.toString())
                    }, now.hour, now.minute, android.text.format.DateFormat.is24HourFormat(context)).show()
                }, now.year, now.monthValue - 1, now.dayOfMonth).apply { datePicker.minDate = System.currentTimeMillis() }.show()
            }) { Text("Custom date and time…") }
        }
    }, confirmButton = {}, dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}
