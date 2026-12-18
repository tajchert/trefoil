/* Repository entry adapted from T3 Code mobile `AddProjectRepositoryScreen` (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.ui.addproject

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import com.tajchert.trefoil.core.model.ClientState
import com.tajchert.trefoil.ui.TfFieldShape
import com.tajchert.trefoil.ui.tfFieldColors

/** `owner/repo` or `group/project` to look up, or a Git URL to use as it is. */
@Composable
internal fun AddProjectRepositoryStep(state: ClientState, flow: AddProjectFlow, actions: AddProjectActions) {
    // Not saveable: a pasted Git URL may carry credentials, which must not land in the saved instance state.
    var input by remember(flow.id, flow.providerKind) { mutableStateOf(flow.repositoryInput) }
    val kind = flow.providerKind
    val label = if (kind == null) "Git URL" else "Repository"
    val placeholder = when {
        kind == null -> "https://example.com/org/repo.git"
        else -> flow.providers.providers.firstOrNull { it.kind == kind }?.hint ?: if (kind == "gitlab") "group/project" else "owner/repo"
    }
    val enabled = state.canCloneProjects && input.isNotBlank()
    fun submit() { if (enabled) actions.lookup(flow.id, input) }
    OutlinedTextField(input, { next -> if (next != input) { input = next; actions.editRepository(flow.id) } }, singleLine = true,
        label = { Text(label) }, placeholder = { Text(placeholder, maxLines = 1) }, shape = TfFieldShape, colors = tfFieldColors(),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, imeAction = ImeAction.Next),
        keyboardActions = KeyboardActions(onNext = { submit() }),
        modifier = Modifier.fillMaxWidth().testTag("add-project-repository").semantics { contentDescription = label })
    flow.alreadyAdded?.let { AddProjectAlreadyAdded(it, state.canCloneProjects, { actions.openAlreadyAdded(flow.id) }, { actions.cloneAnyway(flow.id) }) }
    // "Open project" is the one primary button once the repository turns out to be added.
    AddProjectSubmit(flow, actions, if (kind == null) "Continue" else "Lookup repository", "Looking up…", enabled, flow.lookingUp, primary = flow.alreadyAdded == null) { submit() }
}

/**
 * The repository is already a project on this machine: opening it is the way on. Cloning anyway stays possible, for a second
 * checkout or a fork that shares the repository key.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AddProjectAlreadyAdded(project: AlreadyAddedProject, canClone: Boolean, onOpen: () -> Unit, onCloneAnyway: () -> Unit) {
    Column(Modifier.fillMaxWidth().testTag("add-project-already-added"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        AddProjectNote("Already added as ${project.title}")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            AddProjectButton("Open project", onOpen, enabled = true, primary = true, modifier = Modifier.testTag("add-project-open-existing"))
            AddProjectButton("Clone anyway", onCloneAnyway, enabled = canClone, primary = false, modifier = Modifier.testTag("add-project-clone-anyway"))
        }
    }
}
