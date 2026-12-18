/* Add project source list adapted from T3 Code mobile `AddProjectSourceScreen` (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.ui.addproject

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.ui.*
import com.tajchert.trefoil.ui.adaptive.TfIconButton
import com.tajchert.trefoil.ui.adaptive.focusRing
import com.tajchert.trefoil.ui.adaptive.handPointer
import com.tajchert.trefoil.ui.adaptive.TfAdaptiveSheet

/** "Add project" as a sheet over the new-thread sheet. */
@Composable
internal fun AddProjectSheet(state: ClientState, ui: ProjectAddUi) {
    val flow = ui.state.flow ?: return
    val actions = ui.actions ?: return
    TfAdaptiveSheet(onDismiss = { actions.close(flow.id) }, dialogMaxWidth = 480.dp) { AddProjectContent(state, flow, actions) }
}

/** Whether the shell is live: nothing is written from a disconnected or stale one. */
internal val ClientState.addProjectOnline: Boolean get() = connection == ConnectionStatus.Connected && shellLive

/** Sheet body, separate from the sheet chrome so it renders and tests standalone. */
@Composable
internal fun AddProjectContent(state: ClientState, flow: AddProjectFlow, actions: AddProjectActions, modifier: Modifier = Modifier) {
    val c = Tf.colors
    val canGoBack = flow.step != AddProjectStep.Source && !flow.creating && !flow.settled
    BackHandler(canGoBack) { actions.back(flow.id) }
    Column(
        modifier.verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 20.dp).testTag("add-project"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (canGoBack) TfIconButton(TfIcons.Back, "Back", { actions.back(flow.id) }, Modifier.size(48.dp), tint = c.text)
            Column(Modifier.weight(1f).padding(start = 4.dp)) {
                Text(addProjectTitle(state, flow), style = MaterialTheme.typography.titleMedium, color = c.text)
                state.environment?.name?.takeIf { it.isNotBlank() }?.let { Text("On $it", style = TrefoilType.meta, color = c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
            TfIconButton(TfIcons.Close, "Close", { actions.close(flow.id) }, Modifier.size(48.dp), tint = c.text)
        }
        if (!state.addProjectOnline) AddProjectNote("Offline or out of date. Changes wait for a live connection.")
        else if (!state.canCreateProjects) AddProjectNote("This connection cannot add projects.")
        when (flow.step) {
            AddProjectStep.Source -> AddProjectSourceStep(state, flow, actions)
            AddProjectStep.Repository -> AddProjectRepositoryStep(state, flow, actions)
            AddProjectStep.Destination -> AddProjectDestinationStep(state, flow, actions)
            AddProjectStep.LocalFolder -> AddProjectLocalFolderStep(state, flow, actions)
            AddProjectStep.NewProject -> AddProjectNewStep(state, flow, actions)
        }
    }
}

private fun addProjectTitle(state: ClientState, flow: AddProjectFlow): String = when (flow.step) {
    AddProjectStep.Source -> "Add project"
    AddProjectStep.Repository -> flow.providerKind?.let { providerLabel(flow, it) } ?: "Git URL"
    AddProjectStep.Destination -> "Clone destination"
    AddProjectStep.LocalFolder -> "Local folder"
    AddProjectStep.NewProject -> "New project"
}

/**
 * The rows for [flow]'s discovery: GitHub and GitLab stay listed (as not ready) when a non-empty discovery leaves them out,
 * and an empty one lists nothing (a server without source control discovery).
 */
internal fun addProjectProviderRows(flow: AddProjectFlow, offered: Map<String, Boolean>): List<SourceControlProvider> {
    val found = flow.providers.providers
    if (found.isEmpty()) return emptyList()
    val missing = listOf(Triple("github", "GitHub", "owner/repo"), Triple("gitlab", "GitLab", "group/project"))
        .filter { (kind, _, _) -> found.none { it.kind == kind } }
        .map { (kind, label, hint) ->
            val (ready, message) = AddProjectRules.readiness(kind, label, null)
            SourceControlProvider(kind, label, available = false, auth = ProviderAuth.Unknown, account = null, host = null, installHint = null, detail = null,
                hint = hint, ready = ready, readinessMessage = message)
        }
    return AddProjectRules.visibleProviders(found + missing, offered)
}

internal fun providerLabel(flow: AddProjectFlow, kind: String): String = flow.providers.providers.firstOrNull { it.kind == kind }?.label
    ?: when (kind) { "github" -> "GitHub"; "gitlab" -> "GitLab"; else -> kind }

@Composable
private fun AddProjectSourceStep(state: ClientState, flow: AddProjectFlow, actions: AddProjectActions) {
    val c = Tf.colors
    val config = state.addProjectConfig
    val canCreate = state.canCreateProjects
    val canClone = state.canCloneProjects
    if (config?.newProjectsRoot != null) AddProjectRow(TfIcons.Plus, "New project", "Start a new Git repository from a name", canCreate, "add-project-new") {
        actions.chooseNewProject(flow.id)
    }
    AddProjectRow(TfIcons.Folder, "Local folder", "Browse a folder on disk", canCreate, "add-project-local") { actions.chooseLocalFolder(flow.id) }
    // A server without clone tracking offers no clone rows at all.
    if (config?.cloneSupported != true) return
    val refusal = "This connection cannot clone projects.".takeIf { !canClone && canCreate }
    AddProjectRow(TfIcons.Link, "Git URL", refusal ?: "Clone from a remote URL", canClone, "add-project-url") { actions.chooseClone(flow.id, null) }
    addProjectProviderRows(flow, config.offeredProviders).forEach { provider ->
        val detail = refusal ?: if (provider.ready) "Clone ${provider.label} ${provider.hint}" else provider.readinessMessage.orEmpty()
        AddProjectRow(TfIcons.Branch, "${provider.label} repository", detail, canClone && provider.ready, "add-project-provider:${provider.kind}") {
            actions.chooseClone(flow.id, provider.kind)
        }
    }
    if (flow.providers.loading) Row(Modifier.fillMaxWidth().padding(8.dp), horizontalArrangement = Arrangement.Center) { WorkingSpinner(color = c.muted) }
    if (flow.providers.failed) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Could not check GitHub or GitLab on this machine.", Modifier.weight(1f).padding(start = 4.dp), style = MaterialTheme.typography.bodySmall, color = c.muted)
        AddProjectButton("Retry", { actions.reloadProviders(flow.id) }, enabled = state.addProjectOnline, primary = false)
    }
}

/** One source: icon, title and what it does, or why it is unavailable. */
@Composable
internal fun AddProjectRow(icon: ImageVector, title: String, detail: String, enabled: Boolean, tag: String, onClick: () -> Unit) {
    val c = Tf.colors
    val shape = RoundedCornerShape(12.dp)
    Surface(onClick = onClick, enabled = enabled, shape = shape, color = c.s2, contentColor = c.text, border = BorderStroke(1.dp, c.line),
        modifier = Modifier.fillMaxWidth().alpha(if (enabled) 1f else .55f).focusRing(shape).handPointer(enabled).testTag(tag).semantics { role = Role.Button }) {
        Row(Modifier.heightIn(min = 56.dp).padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(icon, null, Modifier.size(20.dp), tint = c.muted)
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyMedium)
                if (detail.isNotEmpty()) Text(detail, style = MaterialTheme.typography.bodySmall, color = c.muted)
            }
            if (enabled) Icon(TfIcons.ChevronRight, null, Modifier.size(16.dp), tint = c.muted)
        }
    }
}

@Composable
internal fun AddProjectButton(label: String, onClick: () -> Unit, enabled: Boolean, primary: Boolean, modifier: Modifier = Modifier) {
    val c = Tf.colors
    val shape = RoundedCornerShape(20.dp)
    Surface(onClick = onClick, enabled = enabled, shape = shape, color = if (primary) c.accent else c.s2, contentColor = if (primary) c.onAccent else c.text,
        border = if (primary) null else BorderStroke(1.dp, c.line),
        modifier = modifier.alpha(if (enabled) 1f else .4f).focusRing(shape).handPointer(enabled).semantics { role = Role.Button }) {
        Box(Modifier.height(40.dp).padding(horizontal = 18.dp), contentAlignment = Alignment.Center) {
            Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1)
        }
    }
}

@Composable
internal fun AddProjectNote(text: String) {
    Text(text, Modifier.padding(horizontal = 4.dp).semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall, color = Tf.colors.muted)
}

@Composable
internal fun AddProjectError(text: String) {
    Text(text, Modifier.padding(horizontal = 4.dp).semantics { liveRegion = LiveRegionMode.Polite }.testTag("add-project-error"), style = MaterialTheme.typography.bodySmall, color = Tf.colors.red)
}

/** The step's error and its one button, primary unless [primary] says the step offers a better one; a settled flow only closes. */
@Composable
internal fun AddProjectSubmit(flow: AddProjectFlow, actions: AddProjectActions, label: String, busyLabel: String, enabled: Boolean, busy: Boolean, primary: Boolean = true, onSubmit: () -> Unit) {
    flow.error?.let { AddProjectError(it) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (flow.settled) AddProjectButton("Close", { actions.close(flow.id) }, enabled = true, primary = true)
        else AddProjectButton(if (busy) busyLabel else label, onSubmit, enabled = enabled && !busy, primary = primary, modifier = Modifier.testTag("add-project-submit"))
    }
}
