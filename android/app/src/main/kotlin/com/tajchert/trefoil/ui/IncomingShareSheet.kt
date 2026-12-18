/* Share-to-chat sheet modelled on T3 Code mobile's share intake (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tajchert.trefoil.core.model.ClientState
import com.tajchert.trefoil.core.model.ConnectionStatus
import com.tajchert.trefoil.core.model.Project
import com.tajchert.trefoil.core.model.SavedEnvironment
import com.tajchert.trefoil.core.session.ComposerDraftKey
import com.tajchert.trefoil.share.IncomingShare
import com.tajchert.trefoil.share.PendingShare
import com.tajchert.trefoil.ui.adaptive.TfAdaptiveSheet

/** The share waiting for a destination, as the shell sees it; [pending] null shows nothing. */
@Immutable
data class IncomingShareUi(
    val pending: PendingShare? = null,
    /** Drops the share (cancel, or after it moved into a draft); the token guards against a newer share. */
    val onConsume: (token: Long) -> Unit = {},
)

/** A machine the share can go to. */
@Immutable
data class ShareMachine(val id: String, val name: String)

/**
 * The share destination picker: choose a machine and a project, then Continue opens the new-thread sheet with the text and
 * images in that project's draft. Nothing is sent from here; the draft is reviewed first.
 */
@Composable
internal fun IncomingShareHost(
    ui: IncomingShareUi, state: ClientState, savedEnvironments: List<SavedEnvironment>, onConnect: (SavedEnvironment) -> Unit,
    composerDrafts: ComposerDraftUi, onChosen: (projectId: String) -> Unit,
) {
    val pending = ui.pending ?: return
    androidx.compose.runtime.key(pending.token) {
        val attachments = LocalComposerAttachments.current
        // Only the explicit pick is state: on a cold start the machines load after this sheet opens, so the default must follow them.
        var pickedEnvironment by remember { mutableStateOf<String?>(null) }
        val environmentId = pickedEnvironment?.takeIf { id -> savedEnvironments.any { it.id == id } } ?: state.environment?.id ?: savedEnvironments.firstOrNull()?.id
        var switchTo by remember { mutableStateOf<String?>(null) }
        var picked by remember(environmentId) { mutableStateOf<String?>(null) }
        val connected = state.environment?.id == environmentId && state.connection == ConnectionStatus.Connected
        val connecting = environmentId != null && !connected && savedEnvironments.any { it.id == environmentId } &&
            (state.environment?.id != environmentId || state.connection == ConnectionStatus.Connecting || state.connection == ConnectionStatus.Reconnecting)
        val projects = if (connected) projectsByRecentActivity(state.projects, projectActivity(state.threads)) else emptyList()
        val projectId = picked?.takeIf { id -> projects.any { it.id == id } } ?: projects.firstOrNull()?.id
        val canAttach = attachments.support != null && attachments.canAttach && connected
        // Uploads are supported but the session cannot write right now: wait rather than drop the images silently.
        val imagesBlocked = pending.share.images.isNotEmpty() && connected && attachments.support != null && !attachments.canAttach
        val current = state.environment
        fun choose(id: String) {
            pickedEnvironment = id; switchTo = null
            if (state.environment?.id != id || state.connection != ConnectionStatus.Connected) savedEnvironments.firstOrNull { it.id == id }?.let(onConnect)
        }
        TfAdaptiveSheet(onDismiss = { ui.onConsume(pending.token) }, dialogMaxWidth = 480.dp) {
            IncomingShareContent(
                share = pending.share,
                machines = savedEnvironments.map { ShareMachine(it.id, it.name) }, machineId = environmentId, connecting = connecting, connected = connected,
                projects = projects, projectId = projectId, canAttachImages = canAttach, draftsLoaded = composerDrafts.loaded,
                imagesBlocked = imagesBlocked,
                switchTo = savedEnvironments.firstOrNull { it.id == switchTo }?.let { ShareMachine(it.id, it.name) }, currentName = current?.name,
                onMachine = { id ->
                    // Connecting elsewhere drops the live connection (and what is open on it): ask first.
                    val busy = current != null && current.id != id && state.connection != ConnectionStatus.Disconnected && state.connection != ConnectionStatus.Error
                    if (busy) switchTo = id else choose(id)
                },
                onConfirmSwitch = { switchTo?.let(::choose) },
                onCancelSwitch = { switchTo = null },
                onProject = { picked = it },
                onContinue = {
                    val env = environmentId; val pid = projectId
                    if (env != null && pid != null) {
                        val key = ComposerDraftKey.NewThread(env, pid)
                        pending.share.text?.let { shared ->
                            val existing = composerDrafts.get(key)?.text.orEmpty()
                            composerDrafts.updateText(key, if (existing.isBlank()) shared else existing.trimEnd() + "\n\n" + shared)
                        }
                        if (pending.share.images.isNotEmpty() && canAttach) attachments.onShared(key, pending.share.images)
                        onChosen(pid)
                        ui.onConsume(pending.token)
                    }
                },
                onCancel = { ui.onConsume(pending.token) },
            )
        }
    }
}

/** Stateless body of the share sheet (screenshot-tested). */
@Composable
internal fun IncomingShareContent(
    share: IncomingShare, machines: List<ShareMachine>, machineId: String?, connecting: Boolean, connected: Boolean,
    projects: List<Project>, projectId: String?, canAttachImages: Boolean, draftsLoaded: Boolean,
    onMachine: (String) -> Unit, onProject: (String) -> Unit, onContinue: () -> Unit, onCancel: () -> Unit,
    imagesBlocked: Boolean = false, switchTo: ShareMachine? = null, currentName: String? = null,
    onConfirmSwitch: () -> Unit = {}, onCancelSwitch: () -> Unit = {},
) {
    val c = Tf.colors
    Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp).testTag("incoming-share"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("New chat from share", style = MaterialTheme.typography.titleMedium)
        SharePreview(share)
        if (share.truncated) Text("The shared text was long and has been shortened.", style = MaterialTheme.typography.bodySmall, color = c.muted)
        if (share.skipped > 0) Text(
            if (share.skipped == 1) "1 shared item was left out: unsupported type, too large, or over the limit of ${com.tajchert.trefoil.share.ShareLimits.MAX_IMAGES} images."
            else "${share.skipped} shared items were left out: unsupported type, too large, or over the limit of ${com.tajchert.trefoil.share.ShareLimits.MAX_IMAGES} images.",
            style = MaterialTheme.typography.bodySmall, color = c.muted, modifier = Modifier.testTag("incoming-share-skipped"))
        if (machines.isEmpty()) {
            Text("Pair a machine in Trefoil first, then share again.", style = MaterialTheme.typography.bodySmall, color = c.muted)
        } else {
            if (machines.size > 1) {
                Text("Machine", style = TrefoilType.meta, color = c.muted)
                machines.forEach { m -> HandoffChoiceRow(m.name, null, m.id == machineId, enabled = true, tag = "share-machine:${m.id}") { onMachine(m.id) } }
            }
            if (switchTo != null) Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(c.s2).padding(12.dp).testTag("incoming-share-switch"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Switch to ${switchTo.name}?", style = MaterialTheme.typography.bodyMedium)
                Text(if (currentName != null) "This disconnects from $currentName." else "This closes the current connection.", style = MaterialTheme.typography.bodySmall, color = c.muted)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HandoffButton("Switch", onConfirmSwitch, enabled = true, primary = true)
                    HandoffButton("Stay", onCancelSwitch, enabled = true, primary = false)
                }
            }
            when {
                connecting -> Text("Connecting…", style = MaterialTheme.typography.bodySmall, color = c.muted, modifier = Modifier.testTag("incoming-share-connecting"))
                !connected -> Text("Not connected to this machine. Pick it above or open Machines to reconnect.", style = MaterialTheme.typography.bodySmall, color = c.muted)
                projects.isEmpty() -> Text("This machine has no project to start a chat in.", style = MaterialTheme.typography.bodySmall, color = c.muted)
                else -> {
                    Text("Project", style = TrefoilType.meta, color = c.muted)
                    Column(Modifier.heightIn(max = 260.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        projects.forEach { p -> HandoffChoiceRow(p.title, shortProjectPath(p.path).takeIf { it.isNotBlank() }, p.id == projectId, enabled = true, tag = "share-project:${p.id}") { onProject(p.id) } }
                    }
                }
            }
            if (imagesBlocked) Text("Image uploads are paused while the connection is not writable. Continue unlocks when it is.",
                style = MaterialTheme.typography.bodySmall, color = c.muted, modifier = Modifier.testTag("incoming-share-images-blocked"))
            else if (share.images.isNotEmpty() && connected && !canAttachImages) Text("This machine does not accept image uploads, so the images will be left out.",
                style = MaterialTheme.typography.bodySmall, color = c.red, modifier = Modifier.testTag("incoming-share-no-images"))
        }
        Row(Modifier.padding(bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HandoffButton("Continue", onContinue, enabled = connected && projectId != null && draftsLoaded && !imagesBlocked && switchTo == null, primary = true)
            HandoffButton("Cancel", onCancel, enabled = true, primary = false)
        }
    }
}

@Composable
private fun SharePreview(share: IncomingShare) {
    val c = Tf.colors
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(c.s2).padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        share.text?.let { Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 6, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("incoming-share-text")) }
        if (share.images.isNotEmpty()) Text(if (share.images.size == 1) "1 image" else "${share.images.size} images", style = TrefoilType.meta, color = c.muted, modifier = Modifier.testTag("incoming-share-images"))
    }
}
