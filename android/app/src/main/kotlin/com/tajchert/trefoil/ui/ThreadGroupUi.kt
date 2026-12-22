package com.tajchert.trefoil.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tajchert.trefoil.core.model.ThreadGroup
import com.tajchert.trefoil.core.model.threadGroupName
import com.tajchert.trefoil.core.session.threadGroupNamed
import com.tajchert.trefoil.ui.adaptive.TfIconButton
import java.util.UUID

/** The overflow of a group heading. */
@Composable
internal fun ThreadGroupMenu(
    heading: String, enabled: Boolean, onRename: () -> Unit, onUngroup: () -> Unit,
    actions: GroupHeadingMenu, configured: Boolean, onPin: () -> Unit, onSettle: () -> Unit, onSnooze: () -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        TfIconButton(TfIcons.More, "Group actions for $heading", { open = true }, iconSize = 18.dp, tint = Tf.colors.muted, tooltip = "Group actions")
        DropdownMenu(open, { open = false }) {
            ThreadGroupMenuItems(actions, enabled, configured, { open = false }, onPin, onSettle, onSnooze, onRename, onUngroup)
        }
    }
}

/** The menu's items; split out so previews can render them without a popup. */
@Composable
internal fun ThreadGroupMenuItems(
    actions: GroupHeadingMenu, enabled: Boolean, configured: Boolean, close: () -> Unit,
    onPin: () -> Unit, onSettle: () -> Unit, onSnooze: () -> Unit, onRename: () -> Unit, onUngroup: () -> Unit,
) {
    actions.pin?.let { DropdownMenuItem(text = { Text(it) }, enabled = configured, onClick = { close(); onPin() }) }
    actions.settle?.let { DropdownMenuItem(text = { Text(it) }, enabled = enabled, onClick = { close(); onSettle() }) }
    actions.snooze?.let { DropdownMenuItem(text = { Text(it) }, enabled = configured, onClick = { close(); onSnooze() }) }
    if (actions.pin != null || actions.settle != null || actions.snooze != null) HorizontalDivider()
    DropdownMenuItem(text = { Text("Rename group") }, enabled = enabled, onClick = { close(); onRename() })
    DropdownMenuItem(text = { Text("Ungroup") }, enabled = enabled, onClick = { close(); onUngroup() })
}

/** A tapped row is that very group, even beside another of the same name; a typed name joins a listed match or starts one. */
@Composable
internal fun AddToGroupDialog(groups: List<ThreadGroup>, enabled: Boolean, onDismiss: () -> Unit, onPick: (ThreadGroup) -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Add to group") },
        text = { AddToGroupContent(groups, enabled, name, { name = it }, onPick) },
        confirmButton = { TextButton(enabled = enabled && threadGroupName(name) != null, onClick = {
            threadGroupName(name)?.let { onPick(threadGroupNamed(groups, it, UUID.randomUUID().toString())) }
        }) { Text("Add to new group") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}

/** The dialog's body; split out so previews can render it without a window. */
@Composable
internal fun AddToGroupContent(groups: List<ThreadGroup>, enabled: Boolean, name: String, onNameChange: (String) -> Unit, onPick: (ThreadGroup) -> Unit) {
    Column(Modifier.verticalScroll(rememberScrollState())) {
        groups.forEach { group ->
            Row(Modifier.fillMaxWidth().clickable(enabled = enabled, role = Role.Button) { onPick(group) }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(group.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (groups.isNotEmpty()) HorizontalDivider(Modifier.padding(vertical = 8.dp))
        OutlinedTextField(name, { onNameChange(it.take(80)) }, Modifier.fillMaxWidth(), label = { Text("New group name") }, singleLine = true)
    }
}

@Composable
internal fun RenameGroupDialog(current: String, enabled: Boolean, onDismiss: () -> Unit, onRename: (String) -> Unit) {
    var name by rememberSaveable(current) { mutableStateOf(current) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Rename group") },
        text = { OutlinedTextField(name, { name = it.take(80) }, label = { Text("Name") }, singleLine = true,
            supportingText = { Text("Older settled threads that are not loaded keep the old name.") }) },
        confirmButton = { TextButton(enabled = enabled && threadGroupName(name) != null, onClick = { threadGroupName(name)?.let(onRename) }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}

@Composable
internal fun UngroupDialog(name: String, count: Int, enabled: Boolean, onDismiss: () -> Unit, onUngroup: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Ungroup “$name”?") },
        text = { Text("${if (count == 1) "Its thread stays" else "Its $count threads stay"} in the list, without the group. " +
            "Older settled threads that are not loaded stay grouped.") },
        confirmButton = { TextButton(enabled = enabled, onClick = onUngroup) { Text("Ungroup") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}


@Composable
internal fun GroupSnoozeBlockedDialog(reason: String, onDismiss: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Could not snooze group") }, text = { Text(reason) },
        confirmButton = { TextButton(onClick = onDismiss) { Text("OK") } })
}
