package com.tajchert.trefoil.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.sp
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.downloads.*
import com.tajchert.trefoil.ui.adaptive.TfIconButton
import java.util.Locale

/** UI-origin identity accompanies every remote action; local completed-file actions work offline. */
data class FileDownloadUi(
    val environmentId: String? = null,
    val threadId: String? = null,
    val canDownload: Boolean = false,
    val downloads: Map<DownloadKey, FileDownloadState> = emptyMap(),
    val onDownload: (String, String, RemoteFileReference) -> Unit = { _, _, _ -> },
    val onCancel: (String, String, RemoteFileReference) -> Unit = { _, _, _ -> },
    val onOpen: (CompletedDownload) -> Unit = {},
    val onShare: (CompletedDownload) -> Unit = {},
    val onInstall: (CompletedDownload) -> Unit = {},
    val imageLoader: InlineImageLoader? = null,
    val htmlLoader: HtmlRenderLoader? = null,
)
internal val LocalFileDownloadUi = staticCompositionLocalOf { FileDownloadUi() }

@Composable
internal fun MessageFileCards(message: ConversationMessage, modifier: Modifier = Modifier) {
    // Images the markdown already draws in place (only with a loader, see MdImage) are not repeated in the trailing list.
    val drawsInline = LocalFileDownloadUi.current.imageLoader != null
    val files = remember(message, drawsInline) {
        if (message.streaming) emptyList()
        else if (!drawsInline || message.role != "assistant") message.remoteFiles()
        // The same parse the screen draws from, so a dropped card is always an image shown above.
        else inlineImageReferences(message.text).map { it.identity }.toSet().let { inline -> message.remoteFiles().filter { it.identity !in inline } }
    }
    if (files.isEmpty()) return
    Column(modifier.padding(top = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        files.forEach { reference -> key(reference.identity) { InlineOrCard(reference) } }
    }
}

@Composable
internal fun DownloadFileCard(reference: RemoteFileReference, modifier: Modifier = Modifier) {
    val ui = LocalFileDownloadUi.current
    val key = ui.environmentId?.let { environmentId -> ui.threadId?.let { DownloadKey(environmentId, it, reference.identity) } }
    val state = ui.downloads[key]
    val completed = state?.completed?.takeIf { state.status == DownloadStatus.Complete }
    val downloading = state?.status == DownloadStatus.Downloading
    val apk = reference.fileName.endsWith(".apk", ignoreCase = true) || reference.mimeType == DownloadFileActions.APK_MIME
    fun remoteAction(action: (String, String, RemoteFileReference) -> Unit) {
        val environment = ui.environmentId ?: return
        val thread = ui.threadId ?: return
        action(environment, thread, reference)
    }
    Surface(modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp), color = Tf.colors.s1, contentColor = Tf.colors.text, border = BorderStroke(1.dp, Tf.colors.line)) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (apk) Icon(Icons.Default.Android, null, Modifier.size(22.dp), tint = Tf.colors.muted) else Icon(TfIcons.File, null, Modifier.size(22.dp), tint = Tf.colors.muted)
                Column(Modifier.weight(1f)) {
                    Text(completed?.displayName ?: reference.fileName, style = TrefoilType.mono.copy(fontSize = 13.sp), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    val label = when {
                        completed != null -> "${fileByteLabel(completed.sizeBytes)} · Saved to Downloads/Trefoil"
                        downloading -> fileByteLabel(state.bytesDownloaded) + (state.totalBytes?.let { " / ${fileByteLabel(it)}" } ?: " downloaded")
                        state?.status == DownloadStatus.Cancelled -> "Download cancelled"
                        state?.status == DownloadStatus.Failed -> "Download failed"
                        else -> listOfNotNull(if (apk) "Android package" else "File", reference.sizeBytes?.let(::fileByteLabel)).joinToString(" · ")
                    }
                    Text(label, Modifier.padding(top = 3.dp), style = TrefoilType.meta.copy(fontSize = 12.sp), color = Tf.colors.muted)
                }
                when {
                    downloading -> TfIconButton(Icons.Default.Close, "Cancel download ${reference.fileName}", { remoteAction(ui.onCancel) })
                    completed != null -> TfIconButton(Icons.Default.Refresh, "Download fresh copy of ${reference.fileName}", { remoteAction(ui.onDownload) }, enabled = ui.canDownload && key != null)
                    completed == null -> {
                        val retry = state?.status in setOf(DownloadStatus.Cancelled, DownloadStatus.Failed)
                        TfIconButton(Icons.Default.Download, if (retry) "Retry download ${reference.fileName}" else "Download ${reference.fileName}", { remoteAction(ui.onDownload) }, enabled = ui.canDownload && key != null)
                    }
                }
            }
            if (downloading) {
                val total = state.totalBytes
                if (total != null && total > 0) LinearProgressIndicator(progress = { (state.bytesDownloaded.toDouble() / total).coerceIn(0.0, 1.0).toFloat() }, modifier = Modifier.fillMaxWidth().padding(top = 12.dp))
                else LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 12.dp))
            }
            if (state?.status in setOf(DownloadStatus.Failed, DownloadStatus.Cancelled)) Text(state?.error ?: "Tap Retry to try again.", Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            if (completed != null) Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { ui.onShare(completed) }) { Icon(Icons.Default.Share, null, Modifier.size(16.dp)); Spacer(Modifier.width(6.dp)); Text("Share") }
                FilledTonalButton(onClick = { if (completed.isApk) ui.onInstall(completed) else ui.onOpen(completed) }) {
                    Icon(if (completed.isApk) Icons.Default.InstallMobile else Icons.Default.OpenInNew, null, Modifier.size(17.dp))
                    Spacer(Modifier.width(6.dp)); Text(if (completed.isApk) "Install" else "Open")
                }
            }
        }
    }
}

/** One decimal in binary units; the unit is chosen after rounding, so a size just under the next unit reads "1.0 MB", never "1024.0 KB". */
internal fun fileByteLabel(bytes: Long): String {
    if (bytes < 1024) return "${bytes.coerceAtLeast(0)} B"
    var value = bytes / 1024.0
    for (unit in listOf("KB", "MB")) {
        val text = String.format(Locale.ROOT, "%.1f", value)
        if (text.toDouble() < 1024) return "$text $unit"
        value /= 1024
    }
    return String.format(Locale.ROOT, "%.1f GB", value)
}
