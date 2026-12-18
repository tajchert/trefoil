package com.tajchert.trefoil.ui

import android.content.SharedPreferences
import androidx.compose.animation.core.animate
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.session.canSnoozeThread
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.time.Instant
import kotlin.math.abs
import kotlin.math.roundToInt

/** What swiping a thread row does: one of the row menu's actions, or nothing. */
enum class SwipeAction(val key: String, val label: String) {
    None("none", "Nothing"),
    Settle("settle", "Settle or un-settle"),
    Pin("pin", "Pin or unpin"),
    Snooze("snooze", "Snooze or wake"),
    Rename("rename", "Rename"),
    Copy("copy-thread", "Copy thread"),
    ;

    companion object {
        fun of(key: String?): SwipeAction = entries.firstOrNull { it.key == key } ?: None
    }
}

/** This device's row swipes. Both default to [SwipeAction.None]: a list that does not swipe. */
data class SwipeActions(val right: SwipeAction = SwipeAction.None, val left: SwipeAction = SwipeAction.None)

private const val SWIPE_RIGHT_PREF = "threadSwipeRight"
private const val SWIPE_LEFT_PREF = "threadSwipeLeft"

internal fun loadSwipeActions(prefs: SharedPreferences): SwipeActions =
    SwipeActions(SwipeAction.of(prefs.getString(SWIPE_RIGHT_PREF, null)), SwipeAction.of(prefs.getString(SWIPE_LEFT_PREF, null)))

internal fun saveSwipeActions(prefs: SharedPreferences, actions: SwipeActions) {
    prefs.edit().putString(SWIPE_RIGHT_PREF, actions.right.key).putString(SWIPE_LEFT_PREF, actions.left.key).apply()
}

/**
 * [content] with this device's swipes for [thread]. An action the row menu would have disabled leaves its side inert;
 * snoozing and renaming open the menu's own dialogs.
 */
@Composable
internal fun ThreadSwipeRow(
    state: ClientState, thread: ThreadSummary, swipes: SwipeActions, onAction: (ThreadTarget, ThreadAction, String?) -> Unit,
    content: @Composable () -> Unit,
) {
    val environmentId = state.environment?.id
    if (environmentId == null || swipes == SwipeActions()) { content(); return }
    val target = ThreadTarget(environmentId, thread.id)
    var rename by rememberSaveable { mutableStateOf(false) }
    var title by rememberSaveable(thread.title) { mutableStateOf(thread.title) }
    var snooze by rememberSaveable { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    val writable = threadRowWritable(state, thread)
    val configured = writable && state.threadActionsConfigured
    fun rowSwipe(action: SwipeAction): RowSwipe? = when (action) {
        SwipeAction.None -> null
        SwipeAction.Settle -> (thread.settledOverride == "settled").let { settled ->
            RowSwipe(if (settled) "Un-settle" else "Settle") { onAction(target, if (settled) ThreadAction.Unsettle else ThreadAction.Settle, null) }.takeIf { writable }
        }
        SwipeAction.Pin -> (thread.pinnedAt != null).let { pinned ->
            RowSwipe(if (pinned) "Unpin" else "Pin") { onAction(target, if (pinned) ThreadAction.Unpin else ThreadAction.Pin, null) }.takeIf { configured }
        }
        SwipeAction.Snooze -> if (runCatching { Instant.parse(thread.snoozedUntil).isAfter(Instant.now()) }.getOrDefault(false)) {
            RowSwipe("Wake") { onAction(target, ThreadAction.Wake, null) }.takeIf { configured }
        } else RowSwipe("Snooze") { snooze = true }.takeIf { configured && canSnoozeThread(thread) }
        SwipeAction.Rename -> RowSwipe("Rename") { rename = true }.takeIf { writable }
        SwipeAction.Copy -> RowSwipe("Copy thread") { clipboard.setText(AnnotatedString(threadCopyReference(target))) }
    }
    SwipeableRow(rowSwipe(swipes.right), rowSwipe(swipes.left), content)
    if (rename) RenameThreadDialog(title, { title = it }, enabled = writable, onDismiss = { rename = false }) { rename = false; onAction(target, ThreadAction.Rename, title) }
    if (snooze) SnoozeDialog("Snooze thread", enabled = configured, onDismiss = { snooze = false }) { until -> onAction(target, ThreadAction.Snooze, until) }
}

/** A swipe as one row offers it: what releasing past the threshold does, and what the revealed strip says. */
internal class RowSwipe(val label: String, val run: () -> Unit)

/**
 * The content slides with a horizontal drag towards a side that has an action and reveals its name; releasing past a third
 * of the row (at most 120dp) runs it, and the row always slides back. Drags towards a side without one are left to whatever
 * is around the row (the drawer, the list).
 */
@Composable
internal fun SwipeableRow(right: RowSwipe?, left: RowSwipe?, content: @Composable () -> Unit) {
    val c = Tf.colors
    var offset by remember { mutableFloatStateOf(0f) }
    var armed by remember { mutableStateOf(false) }
    val currentRight by rememberUpdatedState(right)
    val currentLeft by rememberUpdatedState(left)
    val scope = rememberCoroutineScope()
    Box(Modifier.fillMaxWidth().pointerInput(Unit) {
        var slideBack: Job? = null
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            var start = 0f
            val first = awaitHorizontalTouchSlopOrCancellation(down.id) { change, over ->
                if (over > 0 && currentRight != null || over < 0 && currentLeft != null) { change.consume(); start = over }
            } ?: return@awaitEachGesture
            val threshold = minOf(size.width / 3f, 120.dp.toPx())
            fun move(to: Float) {
                offset = to.coerceIn(if (currentLeft == null) 0f else -size.width.toFloat(), if (currentRight == null) 0f else size.width.toFloat())
                armed = abs(offset) >= threshold
            }
            // A row still sliding back would fight the new drag.
            slideBack?.cancel()
            move(start)
            val released = horizontalDrag(first.id) { move(offset + it.positionChange().x); it.consume() }
            if (released && armed) (if (offset > 0) currentRight else currentLeft)?.run?.invoke()
            armed = false
            slideBack = scope.launch { animate(offset, 0f) { value, _ -> offset = value } }
        }
    }) {
        val revealed by remember { derivedStateOf { if (offset > 0f) 1 else if (offset < 0f) -1 else 0 } }
        if (revealed != 0) (if (revealed > 0) right else left)?.let { swipe ->
            Box(Modifier.matchParentSize().padding(horizontal = 8.dp).background(if (armed) c.accent.copy(alpha = .2f) else c.s2),
                contentAlignment = if (revealed > 0) Alignment.CenterStart else Alignment.CenterEnd) {
                Text(swipe.label, Modifier.padding(horizontal = 20.dp), style = TrefoilType.meta, color = if (armed) c.text else c.muted)
            }
        }
        // Opaque only over the strip, so a group's connector line behind a resting row stays visible.
        Box(Modifier.layout { measurable, constraints ->
            val placeable = measurable.measure(constraints)
            layout(placeable.width, placeable.height) { placeable.place(IntOffset(offset.roundToInt(), 0)) }
        }.then(if (revealed != 0) Modifier.background(c.bg) else Modifier)) { content() }
    }
}

@Composable
internal fun SwipeActionsDialog(actions: SwipeActions, onChange: (SwipeActions) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Swipe actions") },
        text = { SwipeActionsSettings(actions, onChange) },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } })
}

/** The dialog's body; split out so previews can render it without a window. */
@Composable
internal fun SwipeActionsSettings(actions: SwipeActions, onChange: (SwipeActions) -> Unit) {
    Column(Modifier.verticalScroll(rememberScrollState())) {
        SwipeSide("Swipe right", actions.right) { onChange(actions.copy(right = it)) }
        Spacer(Modifier.height(12.dp))
        SwipeSide("Swipe left", actions.left) { onChange(actions.copy(left = it)) }
    }
}

@Composable
private fun SwipeSide(title: String, chosen: SwipeAction, choose: (SwipeAction) -> Unit) {
    Column(Modifier.fillMaxWidth().selectableGroup()) {
        Text(title, Modifier.semantics { heading() }, style = TrefoilType.rowTitle)
        SwipeAction.entries.forEach { action ->
            Row(Modifier.fillMaxWidth().selectable(selected = action == chosen, role = Role.RadioButton, onClick = { choose(action) }).heightIn(min = 40.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                RadioButton(selected = action == chosen, onClick = null)
                Text(action.label)
            }
        }
    }
}
