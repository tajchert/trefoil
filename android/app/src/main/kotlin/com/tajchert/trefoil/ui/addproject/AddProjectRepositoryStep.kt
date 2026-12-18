/* Repository entry adapted from T3 Code mobile `AddProjectRepositoryScreen` (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.ui.addproject

import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.text.input.KeyboardCapitalization
import com.tajchert.trefoil.core.model.ClientState
import com.tajchert.trefoil.ui.TfFieldShape
import com.tajchert.trefoil.ui.tfFieldColors

/** `owner/repo` or `group/project` to look up, or a Git URL to use as it is. */
@Composable
internal fun AddProjectRepositoryStep(state: ClientState, flow: AddProjectFlow, actions: AddProjectActions) {
    var input by rememberSaveable(flow.id, flow.providerKind) { mutableStateOf(flow.repositoryInput) }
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
    AddProjectSubmit(flow, actions, if (kind == null) "Continue" else "Lookup repository", "Looking up…", enabled, flow.lookingUp) { submit() }
}
