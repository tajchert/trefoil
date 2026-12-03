/* Attachment upload contract and limits adapted from T3 Code contracts/assets.ts & model.ts (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.core.model

/** Wire limits matching T3 Code's `packages/contracts` attachment schemas. */
const val MAX_ATTACHMENT_COUNT = 100
const val MAX_IMAGE_ATTACHMENT_BYTES = 10L * 1024 * 1024
const val MAX_TOTAL_IMAGE_ATTACHMENT_BYTES = 80L * 1024 * 1024
const val MAX_FILE_ATTACHMENT_BYTES = 50L * 1024 * 1024

val SUPPORTED_IMAGE_ATTACHMENT_MIME_TYPES: Set<String> = setOf(
    "image/gif",
    "image/jpeg",
    "image/png",
    "image/webp",
)

enum class OutgoingAttachmentKind(val wire: String) {
    Image("image"),
    File("file"),
}

/** Validated metadata sent to `attachments.createUploadUrl`. `toString()` is redacted. */
data class AttachmentUploadSpec(
    val kind: OutgoingAttachmentKind,
    val name: String,
    val mimeType: String,
    val sizeBytes: Long,
) {
    override fun toString() = "AttachmentUploadSpec(kind=$kind, sizeBytes=$sizeBytes)"
}

/** Server-issued attachment ready to attach to `message.dispatch` or `orchestration.launchThread`. */
data class UploadedAttachment(
    val kind: OutgoingAttachmentKind,
    val id: String,
    val name: String,
    val mimeType: String,
    val sizeBytes: Long,
) {
    override fun toString() = "UploadedAttachment(kind=$kind, sizeBytes=$sizeBytes)"
}

data class AttachmentUploadProgress(val bytesUploaded: Long, val totalBytes: Long)

private val MIME_TOKEN = Regex("^[A-Za-z0-9!#$&^_.+-]+/[A-Za-z0-9!#$&^_.+-]+$")
private val ATTACHMENT_ID_PATTERN = Regex("^[A-Za-z0-9_-]{1,128}$")

fun isValidAttachmentId(value: String): Boolean = ATTACHMENT_ID_PATTERN.matches(value)

fun sanitizeAttachmentFileName(value: String): String =
    value.substringAfterLast('/').substringAfterLast('\\')
        .filter { !it.isISOControl() }
        .trim()
        .take(255)
        .takeIf { it.isNotEmpty() && it !in setOf(".", "..") }
        ?: "attachment"

fun normalizeAttachmentMimeType(mimeType: String?, fileName: String): String {
    val cleaned = mimeType?.substringBefore(';')?.trim()?.lowercase()
        ?.takeIf { it.length <= 100 && MIME_TOKEN.matches(it) }
    if (cleaned != null && cleaned != "application/octet-stream") return cleaned
    return when (fileName.substringAfterLast('.', "").lowercase()) {
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "pdf" -> "application/pdf"
        "txt", "log", "md" -> "text/plain"
        "json" -> "application/json"
        "zip" -> "application/zip"
        "apk" -> "application/vnd.android.package-archive"
        else -> cleaned ?: "application/octet-stream"
    }
}

fun classifyAttachmentKind(mimeType: String): OutgoingAttachmentKind =
    if (mimeType.lowercase() in SUPPORTED_IMAGE_ATTACHMENT_MIME_TYPES) OutgoingAttachmentKind.Image else OutgoingAttachmentKind.File

fun validateAttachmentUploadSpec(name: String, mimeType: String?, sizeBytes: Long): Result<AttachmentUploadSpec> {
    val cleanName = sanitizeAttachmentFileName(name)
    if (sizeBytes < 1L) return Result.failure(IllegalArgumentException("$cleanName is empty and cannot be attached."))
    val normalizedMime = normalizeAttachmentMimeType(mimeType, cleanName)
    val kind = classifyAttachmentKind(normalizedMime)
    val limit = if (kind == OutgoingAttachmentKind.Image) MAX_IMAGE_ATTACHMENT_BYTES else MAX_FILE_ATTACHMENT_BYTES
    if (sizeBytes > limit) {
        val limitMb = limit / (1024 * 1024)
        return Result.failure(IllegalArgumentException("$cleanName exceeds the $limitMb MiB upload limit."))
    }
    return Result.success(AttachmentUploadSpec(kind, cleanName, normalizedMime, sizeBytes))
}

/** Validates combined count and total image bytes across one message's attachments; returns null when valid. */
fun validateOutgoingAttachments(specs: List<AttachmentUploadSpec>): String? {
    if (specs.size > MAX_ATTACHMENT_COUNT) {
        return "You can attach up to $MAX_ATTACHMENT_COUNT files per message."
    }
    val totalImageBytes = specs.sumOf {
        if (it.kind == OutgoingAttachmentKind.Image || it.mimeType.lowercase() in SUPPORTED_IMAGE_ATTACHMENT_MIME_TYPES) it.sizeBytes else 0L
    }
    if (totalImageBytes > MAX_TOTAL_IMAGE_ATTACHMENT_BYTES) {
        return "Images can total up to ${MAX_TOTAL_IMAGE_ATTACHMENT_BYTES / (1024 * 1024)} MiB per message."
    }
    return null
}

fun UploadedAttachment.toUploadSpec(): AttachmentUploadSpec = AttachmentUploadSpec(kind, name, mimeType, sizeBytes)
