/* Attachment limits adapted from T3 Code contracts chatAttachment.ts / assets.ts and
 * client-runtime imageAttachmentSize.ts (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.core.model

import java.io.InputStream

/** Wire `type` of a message attachment: images go to the provider as images, everything else as a file. */
enum class AttachmentKind(val wire: String) { Image("image"), File("file") }

/**
 * Server `environment.capabilities.attachmentUploads` (JSON `true`) with `fileAttachments.maxUploadBytes`. Null on
 * [ClientState.attachmentUploads] when the server does not take uploads: the composer then offers no attachments.
 * [maxFileBytes] is null when the server takes images only; otherwise it is already capped at
 * [AttachmentLimits.MAX_FILE_BYTES] (larger files need a direct route, which this client does not claim).
 */
data class AttachmentUploadSupport(val maxFileBytes: Long? = null) {
    val files: Boolean get() = maxFileBytes != null
}

/**
 * Bytes to upload: [open] is called once per upload and must yield exactly [sizeBytes] bytes (the signed upload
 * slot is minted for that size). Never logged.
 */
class AttachmentSource(val kind: AttachmentKind, val name: String, val mimeType: String, val sizeBytes: Long, val open: () -> InputStream)

/** An upload the server stored as a pending attachment; referenced by id in `message.dispatch` / `thread.launch`. */
data class UploadedAttachment(val kind: AttachmentKind, val id: String, val name: String, val mimeType: String, val sizeBytes: Long)

/** T3 `PROVIDER_SEND_TURN_*` limits and the image fit rule (`IMAGE_ATTACHMENT_MAX_EDGE`). */
object AttachmentLimits {
    const val MAX_ATTACHMENTS = 100
    const val MAX_IMAGE_BYTES = 10L * 1024 * 1024
    const val MAX_TOTAL_IMAGE_BYTES = 80L * 1024 * 1024
    const val MAX_FILE_BYTES = 50L * 1024 * 1024
    const val MAX_NAME_LENGTH = 255
    const val MAX_MIME_LENGTH = 100
    /** Longest edge of a resized photo, as T3 mobile's default "Resize images" setting. */
    const val IMAGE_MAX_EDGE = 2000
    /** Image types a provider takes as images; another image type is sent as a file or converted to JPEG. */
    val IMAGE_MIME_TYPES = setOf("image/gif", "image/jpeg", "image/png", "image/webp")

    fun isSupportedImageMime(mimeType: String): Boolean = mimeType.lowercase() in IMAGE_MIME_TYPES

    /** The size a photo is scaled to so its longest edge is [IMAGE_MAX_EDGE], or null when it already fits. */
    fun fitImageSize(width: Int, height: Int): Pair<Int, Int>? {
        val longest = maxOf(width, height)
        if (longest <= IMAGE_MAX_EDGE) return null
        val scale = IMAGE_MAX_EDGE.toDouble() / longest
        return Pair(
            (Math.round(width * scale).toInt()).coerceIn(1, IMAGE_MAX_EDGE),
            (Math.round(height * scale).toInt()).coerceIn(1, IMAGE_MAX_EDGE),
        )
    }

    /** A name the server accepts: trimmed, no path or control characters, at most 255 characters; null when nothing is left. */
    fun safeName(name: String): String? = name.substringAfterLast('/').substringAfterLast('\\').filter { !it.isISOControl() }.trim()
        .take(MAX_NAME_LENGTH).trim().takeIf { it.isNotEmpty() && it != "." && it != ".." }

    /** Why the server would refuse this upload (`AttachmentCreateUploadUrlInput`), or null when it fits. */
    fun refusal(kind: AttachmentKind, name: String, mimeType: String, sizeBytes: Long, support: AttachmentUploadSupport): String? {
        val label = safeName(name) ?: return "The file has no usable name"
        if (sizeBytes < 1) return "'$label' is empty"
        if (mimeType.isBlank() || mimeType.length > MAX_MIME_LENGTH) return "'$label' has an unsupported type"
        return when (kind) {
            AttachmentKind.Image -> when {
                !isSupportedImageMime(mimeType) -> "'$label' is not a GIF, JPEG, PNG or WebP image"
                sizeBytes > MAX_IMAGE_BYTES -> "'$label' is larger than 10 MB"
                else -> null
            }
            AttachmentKind.File -> {
                val max = support.maxFileBytes ?: return "This server does not accept file attachments"
                if (sizeBytes > max) "'$label' is larger than ${max / (1024 * 1024)} MB" else null
            }
        }
    }

    /** T3 `getProviderAttachmentLimitError`: at most 100 attachments and 80 MB of images per message. */
    fun messageRefusal(attachments: List<UploadedAttachment>): String? = when {
        attachments.size > MAX_ATTACHMENTS -> "You can attach up to $MAX_ATTACHMENTS files per message"
        attachments.filter { it.kind == AttachmentKind.Image || isSupportedImageMime(it.mimeType) }.sumOf { it.sizeBytes } > MAX_TOTAL_IMAGE_BYTES ->
            "Images can total up to 80 MB per message. Use smaller images or send fewer at once."
        else -> null
    }
}
