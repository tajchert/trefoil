/* Signed attachment upload adapted from T3 Code server/src/assets/AttachmentUpload.ts (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okio.BufferedSink
import java.io.InputStream
import java.util.concurrent.TimeUnit

private val SIGNED_UPLOAD_PATH = Regex("^/api/attachments/upload/(?!\\.{1,2}$)[A-Za-z0-9_.-]+$")

/** No cookies, bearer credentials or redirects are used for signed attachment uploads. */
internal class SignedAttachmentUploader(http: OkHttpClient) {
    private val http = http.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .authenticator(Authenticator.NONE)
        .cookieJar(CookieJar.NO_COOKIES)
        .build()

    suspend fun upload(
        environment: SavedEnvironment,
        relativeUrl: String,
        spec: AttachmentUploadSpec,
        openInput: () -> InputStream,
        onProgress: (AttachmentUploadProgress) -> Unit,
        isCurrent: () -> Boolean,
        onCall: (Call?) -> Unit = {},
    ) = withContext(Dispatchers.IO) {
        val base = validatedEnvironmentUrl(environment.baseUrl, environment.allowInsecureHttp)
        val parsed = runCatching { java.net.URI(relativeUrl) }.getOrNull()
        check(
            parsed != null && !parsed.isAbsolute && parsed.rawAuthority == null &&
                parsed.rawQuery == null && parsed.rawFragment == null &&
                relativeUrl.length <= 4096 && SIGNED_UPLOAD_PATH.matches(relativeUrl),
        ) { "Server returned an invalid upload address" }
        val target = base.resolve(relativeUrl) ?: error("Server returned an invalid upload address")
        check(
            target.encodedPath == relativeUrl && target.pathSegments.size == 4 &&
                target.pathSegments.last().none { it == '/' || it == '\\' || it.isISOControl() } &&
                target.pathSegments.last() !in setOf(".", ".."),
        ) { "Server returned an invalid upload address" }
        validatedEnvironmentUrl(target.toString(), environment.allowInsecureHttp)
        check(isCurrent()) { "Connection or selected thread changed; upload cancelled" }

        val ctx = currentCoroutineContext()
        val body = object : RequestBody() {
            override fun contentType(): MediaType? = spec.mimeType.toMediaTypeOrNull()
            override fun contentLength(): Long = spec.sizeBytes
            override fun isOneShot(): Boolean = true
            override fun writeTo(sink: BufferedSink) {
                var sent = 0L
                onProgress(AttachmentUploadProgress(0L, spec.sizeBytes))
                val buffer = ByteArray(32 * 1024)
                openInput().use { input ->
                    while (true) {
                        ctx.ensureActive()
                        check(isCurrent()) { "Connection or selected thread changed; upload cancelled" }
                        val count = input.read(buffer)
                        if (count == -1) break
                        ctx.ensureActive()
                        check(isCurrent()) { "Connection or selected thread changed; upload cancelled" }
                        check(sent + count <= spec.sizeBytes) { "File size changed during upload; try again" }
                        sink.write(buffer, 0, count)
                        sent += count
                        onProgress(AttachmentUploadProgress(sent, spec.sizeBytes))
                    }
                }
                check(sent == spec.sizeBytes) { "File size changed during upload; try again" }
            }
        }
        val call = http.newCall(Request.Builder().url(target).post(body).build())
        call.timeout().timeout(10, TimeUnit.MINUTES)
        val cancellation = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { call.cancel() }
        }
        try {
            onCall(call)
            ctx.ensureActive()
            call.execute().use { response ->
                check(response.isSuccessful) {
                    when (response.code) {
                        401, 403, 404 -> "Upload access expired or was denied; try again"
                        413 -> "${spec.name} exceeds the server upload size limit"
                        else -> "File upload failed (HTTP ${response.code})"
                    }
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: IllegalStateException) {
            throw error
        } catch (_: Exception) {
            ctx.ensureActive()
            throw IllegalStateException("File upload failed. Check the connection and try again.")
        } finally {
            cancellation.cancel()
            onCall(null)
        }
    }
}

internal fun uploadedAttachmentJson(attachment: UploadedAttachment): JsonObject = buildJsonObject {
    put("type", attachment.kind.wire)
    put("id", attachment.id)
    put("name", attachment.name)
    put("mimeType", attachment.mimeType)
    put("sizeBytes", attachment.sizeBytes)
}
