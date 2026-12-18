/* Clone banner adapted from T3 Code mobile `ProjectCloneBanner` (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.ui.addproject

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.ui.*

/** Start waits for this while the selected project has an unfinished clone. */
internal const val CLONE_HOLD = "Wait for the project clone to finish."
internal const val CLONE_STATUS_HOLD = "Checking clone status…"

/** The clone of [projectId] that has not finished; null otherwise. */
internal fun ClientState.unfinishedClone(projectId: String): ProjectCloneProgress? = projectClones[projectId]?.takeIf { it.phase != ClonePhase.Done }

/** Progress of an unfinished clone with Cancel, or why it ended with Retry and Remove project. Controls need [ProjectAddUi.actions]. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ProjectCloneBanner(state: ClientState, clone: ProjectCloneProgress, projectTitle: String, ui: ProjectAddUi, modifier: Modifier = Modifier) {
    val c = Tf.colors
    val environmentId = state.environment?.id
    val action = ui.state.clones[cloneActionKey(environmentId, clone.projectId)]
    val busy = action?.busy == true
    val running = clone.phase == ClonePhase.Running
    Surface(modifier.fillMaxWidth().testTag("project-clone"), shape = RoundedCornerShape(16.dp), color = if (running) c.s2 else c.amberSoft, contentColor = c.text,
        border = BorderStroke(1.dp, if (running) c.line else c.amber.copy(alpha = .45f))) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (running) WorkingSpinner(color = c.muted, animated = !clone.stalled) else Icon(TfIcons.Alert, null, Modifier.size(16.dp), tint = c.amber)
                Text(
                    when (clone.phase) {
                        ClonePhase.Failed -> "Clone failed"
                        ClonePhase.Cancelled -> "Clone cancelled"
                        else -> "Cloning $projectTitle"
                    },
                    Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            if (running) {
                Text(AddProjectRules.cloneSummary(clone), style = TrefoilType.meta, color = if (clone.stalled) c.amber else c.muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                clone.percent?.let { LinearProgressIndicator(progress = { it.coerceIn(0, 100) / 100f }, modifier = Modifier.fillMaxWidth(), color = c.accent, trackColor = c.line, drawStopIndicator = {}) }
            } else clone.error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = c.muted, maxLines = 6, overflow = TextOverflow.Ellipsis) }
            action?.error?.takeIf { action.phase == clone.phase }?.let { AddProjectError(it) }
            val actions = ui.actions
            if (actions != null && environmentId != null && (state.canCloneProjects || state.canCreateProjects)) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (running) AddProjectButton("Cancel", { actions.cancelClone(environmentId, clone.projectId) }, enabled = state.canCloneProjects && !busy, primary = false)
                else {
                    AddProjectButton("Retry", { actions.retryClone(environmentId, clone.projectId) }, enabled = state.canCloneProjects && !busy, primary = true)
                    AddProjectButton("Remove project", { actions.removeProject(environmentId, clone.projectId) }, enabled = state.canCreateProjects && !busy, primary = false)
                }
            }
        }
    }
}
