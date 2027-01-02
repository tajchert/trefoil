/* New project entry adapted from T3 Code mobile `AddProjectNewScreen` (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.ui.addproject

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.tajchert.trefoil.core.model.AddProjectConfig
import com.tajchert.trefoil.core.model.AddProjectRules
import com.tajchert.trefoil.core.model.ClientState
import com.tajchert.trefoil.ui.Tf
import com.tajchert.trefoil.ui.TfFieldShape
import com.tajchert.trefoil.ui.TrefoilType
import com.tajchert.trefoil.ui.tfFieldColors

private const val MAX_PROJECT_NAME = 200

/** Where the server puts a project named [name]: the user's projects folder, or its own on servers that do not report one. */
internal fun newProjectPreview(config: AddProjectConfig?, name: String): String? {
    val destination = config?.newProjectDestination ?: config?.newProjectsRoot
    return if (destination == null || name.isBlank()) null else AddProjectRules.newProjectPathPreview(destination, name.trim())
}

/** A new Git repository from a name, under the server's new-projects folder. */
@Composable
internal fun AddProjectNewStep(state: ClientState, flow: AddProjectFlow, actions: AddProjectActions, initialName: String = "") {
    var name by rememberSaveable(flow.id) { mutableStateOf(initialName) }
    val root = state.addProjectConfig?.newProjectsRoot
    val enabled = state.canCreateProjects && root != null && name.isNotBlank() && !flow.creating && !flow.settled
    fun submit() { if (enabled) actions.createProject(flow.id, name) }
    OutlinedTextField(name, { name = it.take(MAX_PROJECT_NAME) }, singleLine = true, enabled = !flow.creating, label = { Text("Name") },
        placeholder = { Text("My app") }, shape = TfFieldShape, colors = tfFieldColors(),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { submit() }),
        modifier = Modifier.fillMaxWidth().testTag("add-project-name").semantics { contentDescription = "Project name" })
    newProjectPreview(state.addProjectConfig, name)?.let { Text(it, Modifier.padding(horizontal = 4.dp), style = TrefoilType.mono, color = Tf.colors.muted) }
    AddProjectSubmit(flow, actions, "Create", "Creating…", enabled, flow.creating) { submit() }
}
