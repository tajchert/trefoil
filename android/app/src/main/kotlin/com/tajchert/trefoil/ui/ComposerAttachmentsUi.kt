/* Composer attachment menu and chips modelled on T3 Code apps/mobile composer attachments (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.ui

import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tajchert.trefoil.attachments.ComposerAttachment
import com.tajchert.trefoil.attachments.attachmentSendHold
import com.tajchert.trefoil.core.model.AttachmentUploadSupport
import com.tajchert.trefoil.core.session.ComposerDraftKey
import com.tajchert.trefoil.ui.adaptive.TfIconButton
import com.tajchert.trefoil.ui.adaptive.focusRing

/**
 * What composers need for attachments. [support] is the connected server's upload capability (null: no attach control,
 * exactly as before); [canAttach] follows the session's writability. [items] are the attachments per draft.
 */
data class ComposerAttachmentsUi(
    val support: AttachmentUploadSupport? = null,
    val canAttach: Boolean = false,
    val items: Map<ComposerDraftKey, List<ComposerAttachment>> = emptyMap(),
    val resizeImages: Boolean = true,
    val onPicked: (ComposerDraftKey, List<Uri>, Boolean) -> Unit = { _, _, _ -> },
    val onRemove: (ComposerDraftKey, String) -> Unit = { _, _ -> },
    val onRetry: (ComposerDraftKey, String) -> Unit = { _, _ -> },
    val newCaptureUri: () -> Uri? = { null },
    val onResizeImages: (Boolean) -> Unit = {},
    /** Images another app shared into [key]'s draft (only the share sheet calls this). */
    val onShared: (ComposerDraftKey, List<Uri>) -> Unit = { _, _ -> },
) {
    fun of(key: ComposerDraftKey?): List<ComposerAttachment> = key?.let { items[it] }.orEmpty()
    /** Why [key]'s composer holds its send (uploads running or failed), or null. */
    fun sendHold(key: ComposerDraftKey?): String? = attachmentSendHold(of(key))
}

val LocalComposerAttachments = staticCompositionLocalOf { ComposerAttachmentsUi() }

/** The paperclip: Photos (system Photo Picker), Take photo (camera app), File (Storage Access Framework, servers taking files only). */
@Composable
internal fun AttachButton(key: ComposerDraftKey?, modifier: Modifier = Modifier) {
    val ui = LocalComposerAttachments.current
    val support = ui.support ?: return
    if (key == null) return
    val c = Tf.colors
    var open by remember { mutableStateOf(false) }
    var capture by rememberSaveable { mutableStateOf<Uri?>(null) }
    var cameraMissing by remember { mutableStateOf(false) }
    val photos = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_PICK)) { uris -> if (uris.isNotEmpty()) ui.onPicked(key, uris, true) }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> if (uris.isNotEmpty()) ui.onPicked(key, uris, false) }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { taken -> val uri = capture; capture = null; if (taken && uri != null) ui.onPicked(key, listOf(uri), true) }
    Box(modifier) {
        TfIconButton(Icons.Default.AttachFile, "Attach", { cameraMissing = false; open = true }, Modifier.size(48.dp).focusRing(CircleShape).testTag("attach-button"),
            enabled = ui.canAttach, tint = if (ui.canAttach) c.muted else c.muted.copy(alpha = .4f), iconSize = 22.dp,
            tooltip = if (support.files) "Attach photos or files" else "Attach photos")
        DropdownMenu(open, { open = false }) {
            DropdownMenuItem(text = { Text("Photos") }, leadingIcon = { Icon(Icons.Default.PhotoLibrary, null, Modifier.size(18.dp)) }, onClick = {
                open = false; photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            })
            DropdownMenuItem(text = { Text(if (cameraMissing) "No camera app" else "Take photo") }, leadingIcon = { Icon(Icons.Default.PhotoCamera, null, Modifier.size(18.dp)) }, enabled = !cameraMissing, onClick = {
                val uri = runCatching { ui.newCaptureUri() }.getOrNull() ?: return@DropdownMenuItem
                try { capture = uri; camera.launch(uri); open = false } catch (_: ActivityNotFoundException) { capture = null; cameraMissing = true }
            })
            if (support.files) DropdownMenuItem(text = { Text("File") }, leadingIcon = { Icon(Icons.Default.Description, null, Modifier.size(18.dp)) }, onClick = {
                open = false; files.launch(arrayOf("*/*"))
            })
            HorizontalDivider()
            DropdownMenuItem(text = { Text("Resize photos") }, trailingIcon = { Checkbox(ui.resizeImages, null) }, onClick = { ui.onResizeImages(!ui.resizeImages) })
        }
    }
}

/** The draft's attachments above the field: name, size or upload progress, the failure with Retry, and Remove. */
@Composable
internal fun ComposerAttachmentChips(items: List<ComposerAttachment>, onRemove: (String) -> Unit, onRetry: (String) -> Unit, modifier: Modifier = Modifier) {
    if (items.isEmpty()) return
    Row(modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(start = 12.dp, end = 12.dp, top = 10.dp).testTag("attachment-chips"), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items.forEach { ComposerAttachmentChip(it, { onRemove(it.id) }, { onRetry(it.id) }) }
    }
}

@Composable
private fun ComposerAttachmentChip(item: ComposerAttachment, onRemove: () -> Unit, onRetry: () -> Unit) {
    val c = Tf.colors
    val shape = RoundedCornerShape(14.dp)
    val failed = item.error != null
    val status = when {
        failed -> item.error!!
        item.sending -> "Sending…"
        item.uploaded != null -> item.sizeBytes?.let(::formatAttachmentSize) ?: "Ready"
        item.progress != null -> "Uploading ${(item.progress * 100).toInt()}%"
        else -> "Preparing…"
    }
    Row(Modifier.heightIn(min = 48.dp).clip(shape).background(c.s2).border(BorderStroke(1.dp, if (failed) c.red else c.line), shape).testTag("attachment-chip"), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.widthIn(max = 240.dp).padding(start = 10.dp, top = 6.dp, bottom = 6.dp).semantics(mergeDescendants = true) { contentDescription = "${item.name}, $status" },
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(if (item.isImage) Icons.Default.Image else Icons.Default.Description, null, Modifier.size(16.dp), tint = if (failed) c.red else c.muted)
            Column(Modifier.widthIn(min = 72.dp)) {
                Text(item.name, style = TrefoilType.meta.copy(fontSize = 13.sp), color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(status, style = TrefoilType.meta.copy(fontSize = 11.sp), color = if (failed) c.red else c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (item.pending) LinearProgressIndicator(progress = { item.progress ?: 0f }, Modifier.padding(top = 3.dp).width(72.dp), color = c.accent, trackColor = c.line, drawStopIndicator = {})
            }
        }
        if (failed) TfIconButton(Icons.Default.Refresh, "Retry upload", onRetry, Modifier.size(40.dp), iconSize = 16.dp, tint = c.muted)
        // A message referencing it is in flight: removing would delete an attachment the dispatch names.
        TfIconButton(TfIcons.Close, "Remove attachment", onRemove, Modifier.size(40.dp), enabled = !item.sending, iconSize = 14.dp, tint = if (item.sending) c.line else c.muted)
    }
}

internal fun formatAttachmentSize(bytes: Long): String = when {
    bytes >= 1024L * 1024 -> String.format(java.util.Locale.US, "%.1f MB", bytes / (1024.0 * 1024))
    bytes >= 1024 -> "${bytes / 1024} KB"
    else -> "$bytes B"
}

private const val MAX_PICK = 20
