/* Attachment upload contract adapted from T3 Code contracts/assets.ts, contracts/chatAttachment.ts,
 * server assets/AttachmentUpload.ts and mobile lib/attachmentUpload.ts (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okio.BufferedSink
import java.util.concurrent.TimeUnit

/**
 * `environment.capabilities.attachmentUploads` (only JSON `true`) and `fileAttachments.maxUploadBytes` (a positive
 * integer, capped at the usual 50 MB: past it the server wants a direct route). Null when uploads are not offered.
 */
internal fun attachmentUploadSupport(config: JsonObject): AttachmentUploadSupport? {
    val capabilities = (config["environment"] as? JsonObject)?.get("capabilities") as? JsonObject ?: return null
    val uploads = capabilities["attachmentUploads"]
    if (uploads !is JsonPrimitive || uploads.isString || uploads.booleanOrNull != true) return null
    val max = ((capabilities["fileAttachments"] as? JsonObject)?.get("maxUploadBytes") as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
    return AttachmentUploadSupport(max?.takeIf { it >= 1 }?.coerceAtMost(AttachmentLimits.MAX_FILE_BYTES))
}

/** `AttachmentCreateUploadUrlInput`: an image omits `type` (T3 decodes it as `image`); a file says `type: "file"`. */
internal fun attachmentUploadInput(source: AttachmentSource): JsonObject = buildJsonObject {
    if (source.kind == AttachmentKind.File) put("type", "file")
    put("name", AttachmentLimits.safeName(source.name) ?: error("The file has no usable name"))
    put("mimeType", if (source.kind == AttachmentKind.Image) source.mimeType.lowercase() else source.mimeType)
    put("sizeBytes", source.sizeBytes)
}

internal data class AttachmentUploadSlot(val attachmentId: String, val relativeUrl: String)

private val UPLOAD_PATH = Regex("^/api/attachments/upload/[A-Za-z0-9_.-]+$")
private val ATTACHMENT_ID = Regex("^[A-Za-z0-9_-]+$")

/**
 * `AttachmentCreateUploadUrlResult`: an attachment id the message can reference (T3 `ChatAttachmentId`), an exact
 * same-origin `/api/attachments/upload/{token}` path (no authority, query, fragment or dot segment) and a numeric
 * `expiresAt`. Expiry is not compared with the device clock (it may be skewed); the server enforces it and answers an
 * expired slot with 404. Null for anything else.
 */
internal fun attachmentUploadSlot(result: JsonElement): AttachmentUploadSlot? {
    val value = result as? JsonObject ?: return null
    val id = (value["attachmentId"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    val url = (value["relativeUrl"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    val expires = (value["expiresAt"] as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull ?: return null
    if (id.isEmpty() || id.length > 128 || !ATTACHMENT_ID.matches(id)) return null
    if (url.length > 4096 || !UPLOAD_PATH.matches(url) || url.substringAfterLast('/').let { it == "." || it == ".." }) return null
    if (!expires.isFinite()) return null
    return AttachmentUploadSlot(id, url)
}

/**
 * `ChatImageAttachment` / `ChatFileAttachment` references for `message.dispatch` and `initialMessage`. A file is
 * within the usual cap (see [attachmentUploadSupport]), so `fullSizeBytes` is never needed.
 */
/** The slot id of a create result rejected by [attachmentUploadSlot], when it is safe to send back for release. */
internal fun attachmentUploadSlotId(result: JsonElement): String? =
    ((result as? JsonObject)?.get("attachmentId") as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?.takeIf { it.isNotEmpty() && it.length <= 128 && ATTACHMENT_ID.matches(it) }

internal fun attachmentReferences(attachments: List<UploadedAttachment>): JsonArray {
    AttachmentLimits.messageRefusal(attachments)?.let { error(it) }
    return JsonArray(attachments.map { attachment ->
        check(attachment.id.isNotEmpty() && attachment.id.length <= 128 && ATTACHMENT_ID.matches(attachment.id)) { "Attach the file again" }
        buildJsonObject {
            put("type", attachment.kind.wire); put("id", attachment.id)
            put("name", AttachmentLimits.safeName(attachment.name) ?: error("Attach the file again"))
            put("mimeType", attachment.mimeType); put("sizeBytes", attachment.sizeBytes)
        }
    })
}

/**
 * POSTs one attachment's bytes to its signed upload path. Like [SignedFileDownloader]: no cookies, bearer credentials
 * or redirects (the token in the path is the authorization), and the shared environment URL/HTTP-consent policy
 * applies to the base and to the resolved target. The body is streamed with an exact `Content-Length` and must
 * yield exactly [AttachmentSource.sizeBytes]. Bytes are never logged.
 */
internal class SignedAttachmentUploader(http: OkHttpClient) {
    private val http = http.newBuilder().followRedirects(false).followSslRedirects(false).authenticator(Authenticator.NONE).cookieJar(CookieJar.NO_COOKIES).build()

    suspend fun upload(
        environment: SavedEnvironment,
        relativeUrl: String,
        source: AttachmentSource,
        onProgress: (Long, Long) -> Unit,
        isCurrent: () -> Boolean,
        onCall: (Call?) -> Unit = {},
    ): Unit = withContext(Dispatchers.IO) {
        val base = validatedEnvironmentUrl(environment.baseUrl, environment.allowInsecureHttp)
        check(UPLOAD_PATH.matches(relativeUrl)) { "Server returned an invalid upload address" }
        val target = base.resolve(relativeUrl) ?: error("Server returned an invalid upload address")
        check(target.encodedPath == relativeUrl && target.query == null && target.host == base.host && target.port == base.port && target.scheme == base.scheme) { "Server returned an invalid upload address" }
        validatedEnvironmentUrl(target.toString(), environment.allowInsecureHttp)
        check(isCurrent()) { CHANGED }
        val body = object : RequestBody() {
            override fun contentType() = (if (source.kind == AttachmentKind.Image) source.mimeType.lowercase() else source.mimeType).toMediaTypeOrNull()
            override fun contentLength() = source.sizeBytes
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) {
                var sent = 0L
                val buffer = ByteArray(64 * 1024)
                source.open().use { input ->
                    while (true) {
                        val count = input.read(buffer)
                        if (count == -1) break
                        if (!isCurrent()) throw java.io.IOException(CHANGED)
                        if (sent + count > source.sizeBytes) throw SizeChanged()
                        sink.write(buffer, 0, count)
                        sent += count
                        onProgress(sent, source.sizeBytes)
                    }
                }
                if (sent != source.sizeBytes) throw SizeChanged()
            }
        }
        val call = http.newCall(Request.Builder().url(target).post(body).build())
        call.timeout().timeout(10, TimeUnit.MINUTES)
        val cancellation = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) { try { awaitCancellation() } finally { call.cancel() } }
        try {
            onCall(call)
            currentCoroutineContext().ensureActive()
            onProgress(0, source.sizeBytes)
            call.execute().use { response ->
                check(response.isSuccessful) { uploadFailure(response.code) }
            }
        } catch (error: CancellationException) { throw error }
        catch (error: IllegalStateException) { throw error }
        catch (error: SizeChanged) { throw IllegalStateException("The file changed while it was uploading; attach it again") }
        catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            throw IllegalStateException(if (isCurrent()) "Upload failed. Check the connection and try again." else CHANGED)
        }
        finally { cancellation.cancel(); onCall(null) }
    }

    private class SizeChanged : java.io.IOException("size changed")

    private companion object {
        const val CHANGED = "Connection changed; upload cancelled"
        fun uploadFailure(code: Int) = when (code) {
            404 -> "The upload slot expired; try again"
            413 -> "This connection accepts files up to 50 MB"
            507 -> "The server does not have enough disk space for this file"
            else -> "Upload failed (HTTP $code)"
        }
    }
}
