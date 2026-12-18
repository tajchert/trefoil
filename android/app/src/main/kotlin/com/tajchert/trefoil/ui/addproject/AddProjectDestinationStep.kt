/* Clone destination and folder browser adapted from T3 Code mobile `AddProjectDestinationScreen` and `FolderBrowser` (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.ui.addproject

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.ui.*
import com.tajchert.trefoil.ui.adaptive.focusRing
import com.tajchert.trefoil.ui.adaptive.handPointer

/** Where to clone [AddProjectFlow.remoteUrl]: the suggested folder under the base directory, editable and browsable. */
@Composable
internal fun AddProjectDestinationStep(state: ClientState, flow: AddProjectFlow, actions: AddProjectActions) {
    val c = Tf.colors
    val config = state.addProjectConfig
    val directoryName = AddProjectRules.cloneDirectoryName(flow.repository?.nameWithOwner ?: flow.remoteUrl)
    var path by rememberSaveable(flow.id, flow.remoteUrl, stateSaver = TextFieldValue.Saver) {
        val base = AddProjectRules.initialBase(config?.baseDirectory.orEmpty())
        val suggested = AddProjectRules.defaultCloneDestination(base, flow.remoteUrl, config?.ghqCloneLayout == true)
        mutableStateOf(TextFieldValue(suggested, TextRange(suggested.length)))
    }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp), modifier = Modifier.padding(horizontal = 4.dp)) {
        Text(flow.repository?.nameWithOwner ?: "Repository", style = MaterialTheme.typography.bodyMedium, color = c.text)
        Text(flow.remoteUrl.withoutUrlCredentials(), style = TrefoilType.mono, color = c.muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
    val enabled = state.canCloneProjects && path.text.isNotBlank() && !flow.creating && !flow.settled
    fun submit() { if (enabled) actions.clone(flow.id, path.text) }
    AddProjectPathField(path, { path = it }, !flow.creating, ::submit)
    AddProjectSubmit(flow, actions, "Clone", "Starting clone…", enabled, flow.creating) { submit() }
    FolderBrowser(state, flow, path.text, directoryName, cloning = true, enabled = !flow.creating, actions) { path = TextFieldValue(it, TextRange(it.length)) }
}

@Composable
internal fun AddProjectPathField(value: TextFieldValue, onChange: (TextFieldValue) -> Unit, enabled: Boolean, onDone: () -> Unit) {
    OutlinedTextField(value, onChange, singleLine = true, enabled = enabled, label = { Text("Folder path") },
        placeholder = { Text("~/projects/my-app", maxLines = 1) }, shape = TfFieldShape, colors = tfFieldColors(), textStyle = TrefoilType.mono,
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { onDone() }),
        modifier = Modifier.fillMaxWidth().testTag("add-project-path").semantics { contentDescription = "Folder path" })
}

private const val MAX_BROWSE_ROWS = 100

/**
 * Folders of the directory [path] is in, narrowed by what is typed after the last separator. [pinnedName] (the folder a clone
 * creates) stays at the end of the path while browsing and never narrows the list.
 */
@Composable
internal fun FolderBrowser(
    state: ClientState, flow: AddProjectFlow, path: String, pinnedName: String, cloning: Boolean, enabled: Boolean, actions: AddProjectActions,
    onPath: (String) -> Unit,
) {
    val c = Tf.colors
    val windows = state.addProjectConfig?.windowsHost == true
    if (!state.canReadFiles) { AddProjectNote("This connection cannot browse host folders. Type the path instead."); return }
    val directory = browseDirectoryOf(path, windows)
    LaunchedEffect(flow.id, directory, state.addProjectOnline) { if (state.addProjectOnline) actions.browse(flow.id, directory) }
    val browse = flow.browse.takeIf { directory.isNotEmpty() && it.directory == directory } ?: return
    Text("BROWSE FOLDERS", style = TrefoilType.section, color = c.muted, modifier = Modifier.padding(start = 4.dp, top = 8.dp))
    if (browse.result?.pathMissing == true) AddProjectNote(
        if (cloning) "This folder does not exist yet. Cloning creates it." else "This folder does not exist yet. Adding it creates it.")
    else browse.error?.let { AddProjectError(it) }
    Column {
        parentDirectoryOf(directory, windows)?.let { parent ->
            FolderRow("..", "Up one folder", TfIcons.Back, enabled) { onPath(parent + pinnedName) }
        }
        if (browse.loading && browse.result == null) Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.Center) { WorkingSpinner(color = c.muted) }
        val filter = browseFilterOf(path, windows).takeIf { !it.equals(pinnedName, ignoreCase = windows) }.orEmpty()
        val entries = browse.result?.entries.orEmpty().filter { it.name.startsWith(filter, ignoreCase = true) && (filter.startsWith(".") || !it.name.startsWith(".")) }
        entries.take(MAX_BROWSE_ROWS).forEach { entry ->
            FolderRow(entry.name, "Open ${entry.name}", TfIcons.Folder, enabled) {
                onPath(pickedDirectory(directory, entry.name, pinnedName, windows))
            }
        }
        if (entries.size > MAX_BROWSE_ROWS) AddProjectNote("Type a name to narrow the list.")
    }
}

@Composable
private fun FolderRow(name: String, action: String, icon: androidx.compose.ui.graphics.vector.ImageVector, enabled: Boolean, onClick: () -> Unit) {
    val c = Tf.colors
    Row(
        Modifier.fillMaxWidth().heightIn(min = 44.dp).clip(RoundedCornerShape(12.dp)).focusRing().handPointer(enabled)
            .clickable(enabled = enabled, onClickLabel = action, role = Role.Button, onClick = onClick).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(icon, null, Modifier.size(18.dp), tint = c.muted)
        Text(name, style = MaterialTheme.typography.bodyMedium, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

private fun isSeparator(char: Char, windows: Boolean) = char == '/' || (windows && char == '\\')

/** The directory a typed [path] is in, with its trailing separator; empty when there is nothing to browse yet. */
internal fun browseDirectoryOf(path: String, windows: Boolean): String {
    val end = path.indexOfLast { isSeparator(it, windows) }
    return if (end >= 0) path.substring(0, end + 1) else if (path == "~") "~/" else ""
}

/** What is typed after the last separator. */
internal fun browseFilterOf(path: String, windows: Boolean): String =
    if (path == "~") "" else path.substring(path.indexOfLast { isSeparator(it, windows) } + 1)

/** The directory above [directory]; null at a root or at `~/`. */
internal fun parentDirectoryOf(directory: String, windows: Boolean): String? {
    val trimmed = directory.dropLastWhile { isSeparator(it, windows) }
    val end = trimmed.indexOfLast { isSeparator(it, windows) }
    return if (end < 0) null else trimmed.substring(0, end + 1)
}

/** The path after picking [name] in [directory]; a clone keeps [pinnedName] at the end unless that very folder was picked. */
internal fun pickedDirectory(directory: String, name: String, pinnedName: String, windows: Boolean): String {
    val separator = if (windows && '\\' in directory) "\\" else "/"
    return when {
        pinnedName.isEmpty() -> directory + name + separator
        name.equals(pinnedName, ignoreCase = windows) -> directory + name
        else -> directory + name + separator + pinnedName
    }
}

/** Never show `user:password@` of a remote URL. */
internal fun String.withoutUrlCredentials(): String = replace(Regex("^([A-Za-z][A-Za-z0-9+.-]*://)[^/@]*:[^/@]*@"), "$1")
    .replace(Regex("^(https?://)[^/@]+@", RegexOption.IGNORE_CASE), "$1")
