/* Local folder entry adapted from T3 Code mobile `AddProjectLocalScreen` (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.ui.addproject

import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.tajchert.trefoil.core.model.AddProjectRules
import com.tajchert.trefoil.core.model.ClientState

/** An existing folder on the host: typed, or picked in the folder browser. */
@Composable
internal fun AddProjectLocalFolderStep(state: ClientState, flow: AddProjectFlow, actions: AddProjectActions) {
    var path by rememberSaveable(flow.id, stateSaver = TextFieldValue.Saver) {
        val base = AddProjectRules.initialBase(state.addProjectConfig?.baseDirectory.orEmpty())
        mutableStateOf(TextFieldValue(base, TextRange(base.length)))
    }
    val enabled = state.canCreateProjects && path.text.isNotBlank() && !flow.creating && !flow.settled
    // A browsed folder ends with a separator; the project is the folder itself.
    fun submit() {
        if (!enabled) return
        val typed = path.text.trim()
        val windows = state.addProjectConfig?.windowsHost == true
        // "demo /" keeps its separator: without it the space would be trimmed away, naming the sibling "demo".
        val folder = typed.dropLastWhile { it == '/' || (windows && it == '\\') }.takeUnless { it.lastOrNull()?.isWhitespace() == true }.orEmpty()
        // "~/", "/" and a drive root keep their separator.
        actions.addFolder(flow.id, folder.takeIf { it.isNotEmpty() && it != "~" && !it.endsWith(":") } ?: typed)
    }
    AddProjectPathField(path, { path = it }, !flow.creating, ::submit)
    AddProjectSubmit(flow, actions, "Add project", "Adding…", enabled, flow.creating) { submit() }
    FolderBrowser(state, flow, path.text, pinnedName = "", cloning = false, enabled = !flow.creating, actions) { path = TextFieldValue(it, TextRange(it.length)) }
}
