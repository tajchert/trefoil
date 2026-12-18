package com.tajchert.trefoil.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.tajchert.trefoil.core.model.SavedEnvironment

/** The changes to a saved machine that stay on this device. */
class MachineEdits(val rename: (SavedEnvironment, String) -> Unit, val setPinned: (SavedEnvironment, Boolean) -> Unit)

/** One machine's rename and pin actions, as its menu and inspector show them. */
internal class MachineItemEdits(val pinned: Boolean, val rename: () -> Unit, val togglePin: () -> Unit) {
    val pinLabel: String get() = if (pinned) "Unpin" else "Pin"
}

/** The mark beside the name of a pinned machine. */
@Composable
internal fun PinnedMark(environment: SavedEnvironment) {
    if (environment.pinned) Icon(TfIcons.Pin, "Pinned", Modifier.size(14.dp), tint = Tf.colors.muted)
}

/** A new label for [environment]; the machine itself keeps its own name, address and credentials. */
@Composable
internal fun RenameMachineDialog(environment: SavedEnvironment, dismiss: () -> Unit, rename: (String) -> Unit) {
    var name by rememberSaveable(environment.id) { mutableStateOf(environment.name) }
    AlertDialog(onDismissRequest = dismiss, containerColor = Tf.colors.sheet, shape = RoundedCornerShape(28.dp),
        title = { Text("Rename machine") },
        text = { RenameMachineFields(name) { name = it } },
        confirmButton = {
            TextButton(onClick = { dismiss(); rename(name.trim()) }, enabled = name.isNotBlank() && name.trim() != environment.name) { Text("Rename") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancel", color = Tf.colors.muted) } })
}

/** The dialog's body, split out so previews can render it without a window. */
@Composable
internal fun RenameMachineFields(name: String, onName: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedTextField(name, onName, label = { Text("Display name") }, singleLine = true, shape = TfFieldShape,
            colors = tfFieldColors(), modifier = Modifier.fillMaxWidth())
        Text("Only this device shows the new name.", style = TrefoilType.meta, color = Tf.colors.muted)
    }
}
