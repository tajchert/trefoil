package com.tajchert.trefoil.ui

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.ui.adaptive.TfIconButton
import java.util.UUID

/** A locally picked document waiting to be uploaded and attached when the user sends. `toString()` is redacted. */
data class PendingComposerAttachment(
    val localId: String,
    val uriString: String,
    val spec: AttachmentUploadSpec,
) {
    override fun toString() = "PendingComposerAttachment(id=$localId, kind=${spec.kind}, sizeBytes=${spec.sizeBytes})"
}

/** Composer-facing attachment state and callbacks, scoped to the currently visible thread or draft. */
data class ComposerAttachmentUi(
    val pendingForKey: (String) -> List<PendingComposerAttachment> = { emptyList() },
    val uploading: Boolean = false,
    val uploadProgress: String? = null,
    val error: String? = null,
    val onAddUris: (String, List<Uri>) -> Unit = { _, _ -> },
    val onRemove: (String, String) -> Unit = { _, _ -> },
    val onClearError: () -> Unit = {},
)

/** Reads display name, MIME type and exact byte size from [resolver] and validates against T3's upload limits. */
internal fun readDocumentAttachment(resolver: ContentResolver, uri: Uri): Result<PendingComposerAttachment> {
    var displayName: String? = null
    var reportedSize: Long? = null
    runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIndex >= 0 && !cursor.isNull(nameIndex)) displayName = cursor.getString(nameIndex)
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) reportedSize = cursor.getLong(sizeIndex)
            }
        }
    }
    val rawName = displayName?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "attachment"
    val mimeType = runCatching { resolver.getType(uri) }.getOrNull()
    val sizeBytes = reportedSize?.takeIf { it > 0L } ?: run {
        val measured = runCatching {
            resolver.openInputStream(uri)?.use { stream ->
                val buffer = ByteArray(32 * 1024)
                var total = 0L
                val maxProbe = MAX_FILE_ATTACHMENT_BYTES + 1L
                while (total < maxProbe) {
                    val read = stream.read(buffer)
                    if (read == -1) break
                    total += read
                }
                total
            }
        }.getOrNull() ?: return Result.failure(IllegalStateException("Could not read ${sanitizeAttachmentFileName(rawName)}."))
        measured
    }
    return validateAttachmentUploadSpec(rawName, mimeType, sizeBytes).map { spec ->
        PendingComposerAttachment(UUID.randomUUID().toString(), uri.toString(), spec)
    }
}

internal fun formatAttachmentSize(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> "${(bytes + 512L) / 1024L} KB"
    else -> "$bytes B"
}

@Composable
internal fun PendingAttachmentChips(
    attachments: List<PendingComposerAttachment>,
    enabled: Boolean,
    onRemove: (String) -> Unit,
) {
    val c = Tf.colors
    val shape = RoundedCornerShape(12.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(start = 12.dp, end = 12.dp, top = 10.dp)
            .testTag("pending-attachment-strip"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        attachments.forEach { item ->
            Row(
                Modifier
                    .heightIn(min = 36.dp)
                    .widthIn(max = 220.dp)
                    .clip(shape)
                    .background(c.s2)
                    .border(BorderStroke(1.dp, c.line), shape)
                    .padding(start = 10.dp, end = 2.dp, top = 2.dp, bottom = 2.dp)
                    .testTag("pending-attachment-chip"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(TfIcons.File, null, Modifier.size(14.dp), tint = c.muted)
                Column(Modifier.weight(1f, fill = false)) {
                    Text(item.spec.name, style = TrefoilType.meta, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(formatAttachmentSize(item.spec.sizeBytes), style = TrefoilType.mono, color = c.muted, maxLines = 1)
                }
                TfIconButton(
                    TfIcons.Close,
                    "Remove ${item.spec.name}",
                    { onRemove(item.localId) },
                    Modifier.size(32.dp),
                    enabled = enabled,
                    iconSize = 14.dp,
                    tint = c.muted,
                )
            }
        }
    }
}
