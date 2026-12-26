/* Photo resizing modelled on T3 Code apps/mobile composer image resizing (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.attachments

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import com.tajchert.trefoil.core.model.AttachmentKind
import com.tajchert.trefoil.core.model.AttachmentLimits
import com.tajchert.trefoil.core.model.AttachmentSource
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Turns picked content URIs into [AttachmentPick]s. Photos (and image files of a type the server takes) are sent as
 * images; with [resizeImages] on (the default, like T3 mobile) a PNG or JPEG larger than
 * [AttachmentLimits.IMAGE_MAX_EDGE] is scaled down (PNG stays PNG, JPEG at quality 85), and an image type providers do
 * not take (HEIC, AVIF...) from the photo picker or camera is converted to JPEG. Staged copies live in
 * `cacheDir/attachments`; a pick deletes its own when it leaves the composer, and the next start sweeps orphaned
 * `upload-*` copies. Camera captures are kept for a day, because a capture written just before process death is
 * returned to the restored activity. Names and bytes are never logged.
 */
class AndroidAttachmentReader(context: Context) {
    private val app = context.applicationContext
    private val resolver: ContentResolver = app.contentResolver
    private val prefs = app.getSharedPreferences("trefoil.ui", Context.MODE_PRIVATE)
    private val staging = File(app.cacheDir, "attachments")

    init {
        val started = System.currentTimeMillis()
        Thread {
            staging.listFiles()?.filter { file ->
                if (file.name.startsWith(CAPTURE_PREFIX)) file.lastModified() < started - CAPTURE_MAX_AGE_MS else file.lastModified() < started
            }?.forEach { it.delete() }
        }.start()
    }

    var resizeImages: Boolean
        get() = prefs.getBoolean(RESIZE_KEY, true)
        set(value) { prefs.edit().putBoolean(RESIZE_KEY, value).apply() }

    /** A content URI for the camera app to write a new photo into (no CAMERA permission: the camera app takes it). */
    fun newCaptureUri(): Uri {
        staging.mkdirs()
        val file = File(staging, "$CAPTURE_PREFIX${UUID.randomUUID()}.jpg")
        return FileProvider.getUriForFile(app, "${app.packageName}.attachments", file)
    }

    /**
     * [photos]: from the photo picker or camera, so an image of another type is converted rather than sent as a file.
     * [imagesOnly] (shared images): anything that is not a shareable image type now is left out instead of sent as a file.
     */
    suspend fun picks(uris: List<Uri>, photos: Boolean, imagesOnly: Boolean = false): List<AttachmentPick> = withContext(Dispatchers.IO) {
        uris.mapNotNull { uri ->
            val (name, size) = describe(uri)
            val mime = (com.tajchert.trefoil.share.heicAwareMime(resolver.getType(uri)) { name } ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())) ?: "application/octet-stream"
            val image = mime.startsWith("image/") && (photos || AttachmentLimits.isSupportedImageMime(mime))
            // A share was checked once when it arrived; a provider that now answers with another type is not sent as a file.
            if (imagesOnly && (!image || !com.tajchert.trefoil.share.isShareableImageMime(mime))) return@mapNotNull null
            val copies = mutableListOf<File>()
            // Cloud providers can misreport SIZE, which fails the upload on a length mismatch; a retry stages a copy.
            var trustSize = true
            AttachmentPick(name, image, prepare = {
                val reported = size.takeIf { trustSize }
                trustSize = false
                prepare(uri, name, mime, reported, image, copies)
            }, discard = { final ->
                synchronized(copies) { copies.forEach { it.delete() }; copies.clear() }
                if (final) capture(uri)?.delete()
            })
        }
    }

    /** The cache file behind one of our own camera capture URIs, else null. */
    private fun capture(uri: Uri): File? {
        if (uri.authority != "${app.packageName}.attachments") return null
        val name = uri.lastPathSegment?.takeIf { it.startsWith(CAPTURE_PREFIX) && '/' !in it } ?: return null
        return File(staging, name)
    }

    private fun describe(uri: Uri): Pair<String, Long?> {
        var name: String? = null; var size: Long? = null
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 && !cursor.isNull(it) }?.let { name = cursor.getString(it) }
                    cursor.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !cursor.isNull(it) }?.let { size = cursor.getLong(it) }
                }
            }
        }
        if (uri.authority == "${app.packageName}.attachments") name = "photo-${System.currentTimeMillis()}.jpg"
        return Pair(AttachmentLimits.safeName(name.orEmpty()) ?: "attachment", size?.takeIf { it >= 0 })
    }

    private suspend fun prepare(uri: Uri, name: String, mime: String, size: Long?, image: Boolean, copies: MutableList<File>): AttachmentSource = withContext(Dispatchers.IO) {
        val lower = mime.lowercase()
        if (image) {
            val convert = !AttachmentLimits.isSupportedImageMime(lower)
            val resizable = lower == "image/png" || lower == "image/jpeg"
            if (convert || (resizeImages && resizable)) rendered(uri, name, lower, convert, copies)?.let { return@withContext it }
            check(!convert) { "'$name' could not be converted to JPEG" }
        }
        val known = size?.takeIf { it > 0 }
        if (known != null) AttachmentSource(if (image) AttachmentKind.Image else AttachmentKind.File, name, if (image) lower else mime, known) { open(uri) }
        else staged(uri, name, if (image) lower else mime, image, copies)
    }

    /** Decodes, scales to the max edge if needed and encodes; null when the photo already fits and needs no conversion. */
    private fun rendered(uri: Uri, name: String, mime: String, convert: Boolean, copies: MutableList<File>): AttachmentSource? {
        var scaled = false
        val bitmap = try {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                AttachmentLimits.fitImageSize(info.size.width, info.size.height)?.let { (w, h) -> decoder.setTargetSize(w, h); scaled = true }
            }
        } catch (e: Exception) { if (convert) throw IllegalStateException("'$name' could not be read") else return null }
        try {
            if (!scaled && !convert) return null
            val png = mime == "image/png" && !convert
            val outName = if (png || !convert) name else name.substringBeforeLast('.', name) + ".jpg"
            staging.mkdirs()
            val file = newCopy(copies)
            file.outputStream().use { bitmap.compress(if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }
            return AttachmentSource(AttachmentKind.Image, outName, if (png) "image/png" else "image/jpeg", file.length()) { file.inputStream() }
        } finally { bitmap.recycle() }
    }

    /**
     * A provider that does not report (or misreported) a size: copy once so the exact size is known before the upload
     * slot is minted. The copy stops past the largest size the server could take for this kind.
     */
    private fun staged(uri: Uri, name: String, mime: String, image: Boolean, copies: MutableList<File>): AttachmentSource {
        val limit = if (image) AttachmentLimits.MAX_IMAGE_BYTES else AttachmentLimits.MAX_FILE_BYTES
        val file = newCopy(copies)
        open(uri).use { input ->
            file.outputStream().use { output ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var total = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > limit) { file.delete(); throw IllegalStateException("'$name' is larger than ${limit / (1024 * 1024)} MB") }
                    output.write(buffer, 0, read)
                }
            }
        }
        return AttachmentSource(if (image) AttachmentKind.Image else AttachmentKind.File, name, mime, file.length()) { file.inputStream() }
    }

    private fun newCopy(copies: MutableList<File>): File {
        staging.mkdirs()
        return File(staging, "upload-${UUID.randomUUID()}").also { synchronized(copies) { copies += it } }
    }

    private fun open(uri: Uri) = resolver.openInputStream(uri) ?: throw IllegalStateException("The file is no longer available")

    private companion object {
        const val RESIZE_KEY = "attachments.resize_images"
        const val JPEG_QUALITY = 85
        const val CAPTURE_PREFIX = "capture-"
        const val CAPTURE_MAX_AGE_MS = 24L * 60 * 60 * 1000
    }
}
