package com.tajchert.trefoil.voice

import com.tajchert.trefoil.core.model.DictationLanguage
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/** Speech to text for the dictation controller; the seam its tests fake. */
interface WhisperTranscriber {
    /** Transcribes [audio]; [recordedMs] is the clip length the recorder measured. Cancelling cancels the HTTP call. */
    suspend fun transcribe(
        accountId: String,
        token: String,
        audio: File,
        language: DictationLanguage,
        prompt: String?,
        recordedMs: Long,
    ): TranscriptionResult

    /** Checks the token and the account without sending audio. */
    suspend fun verify(accountId: String, token: String): CredentialCheck
}

sealed interface TranscriptionResult {
    data class Text(val text: String) : TranscriptionResult {
        override fun toString() = "Text(<${text.length} chars>)"
    }
    data class Failure(val failure: DictationFailure) : TranscriptionResult
}

/**
 * Cloudflare Workers AI `@cf/openai/whisper-large-v3-turbo`. The audio goes base64-encoded in a JSON body (a raw binary
 * body is rejected). Responses that are silence or a known Whisper silence hallucination become [DictationFailure.NoSpeech].
 *
 * Never logs the token, audio, prompt or transcript. OkHttp 4's `Request.toString()` and `Headers.toString()` include the
 * Authorization header, so no [Request], [Response] or headers object is ever formatted into a message, exception or log
 * here; failures surface only as typed results.
 */
class CloudflareWhisperClient(
    http: OkHttpClient,
    private val baseUrl: HttpUrl = DEFAULT_BASE_URL.toHttpUrl(),
) : WhisperTranscriber {
    private val http = http.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).writeTimeout(60, TimeUnit.SECONDS)
        .build()
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun transcribe(
        accountId: String,
        token: String,
        audio: File,
        language: DictationLanguage,
        prompt: String?,
        recordedMs: Long,
    ): TranscriptionResult {
        if (normalizeApiToken(token) != token) return TranscriptionResult.Failure(DictationFailure.Unauthorized)
        val body = withContext(Dispatchers.IO) {
            try {
                if (!audio.isFile || audio.length() > MAX_AUDIO_BYTES) return@withContext null
                val encoded = Base64.getEncoder().encodeToString(audio.readBytes())
                buildJsonObject {
                    put("audio", encoded)
                    language.whisperCode?.let { put("language", it) }
                    prompt?.takeIf { it.isNotBlank() }?.let { put("initial_prompt", it) }
                    put("vad_filter", true)
                    put("condition_on_previous_text", false)
                }.toString().toRequestBody(JSON_TYPE)
            } catch (_: IOException) { null }
        } ?: return TranscriptionResult.Failure(DictationFailure.Recorder)
        val request = Request.Builder().url(runUrl(accountId)).header("Authorization", "Bearer $token").post(body).build()
        val (code, text) = try { http.newCall(request).awaitBody() } catch (_: IOException) {
            return TranscriptionResult.Failure(DictationFailure.Network)
        }
        return when {
            code == 401 || code == 403 || code == 404 -> TranscriptionResult.Failure(DictationFailure.Unauthorized)
            code == 429 -> TranscriptionResult.Failure(DictationFailure.RateLimited)
            code !in 200..299 -> TranscriptionResult.Failure(DictationFailure.Server)
            else -> parseTranscription(text, recordedMs)
        }
    }

    private fun parseTranscription(body: String?, recordedMs: Long): TranscriptionResult {
        val root = parseObject(body) ?: return TranscriptionResult.Failure(DictationFailure.Server)
        if (root.boolean("success") == false) return TranscriptionResult.Failure(DictationFailure.Server)
        val result = root["result"] as? JsonObject ?: return TranscriptionResult.Failure(DictationFailure.Server)
        val text = result.string("text")?.trim() ?: return TranscriptionResult.Failure(DictationFailure.Server)
        val info = result["transcription_info"] as? JsonObject
        val afterVad = info?.double("duration_after_vad")
        val clipSeconds = info?.double("duration") ?: (recordedMs / 1000.0)
        val noSpeech = (result["segments"] as? JsonArray)?.mapNotNull { (it as? JsonObject)?.double("no_speech_prob") }.orEmpty()
        return if (isSilence(text, afterVad, noSpeech, clipSeconds)) TranscriptionResult.Failure(DictationFailure.NoSpeech)
        else TranscriptionResult.Text(text)
    }

    override suspend fun verify(accountId: String, token: String): CredentialCheck {
        if (accountId.isBlank() || token.isBlank()) return CredentialCheck.MissingCredentials
        if (normalizeApiToken(token) != token) return CredentialCheck.Unauthorized
        val tokenCheck = try {
            val user = verifyToken(baseUrl.newBuilder().addPathSegments("user/tokens/verify").build(), token)
            if (user in 400..499) verifyToken(accountUrl(accountId).addPathSegments("tokens/verify").build(), token) else user
        } catch (_: IOException) { return CredentialCheck.Network }
        when {
            tokenCheck == ACTIVE -> Unit
            tokenCheck in 400..499 || tokenCheck == INACTIVE -> return CredentialCheck.Unauthorized
            else -> return CredentialCheck.Error
        }
        // An input without audio reaches the model unbilled; Cloudflare answers 400 code 5006 "Bad input" when the account and
        // token can run it, 404 code 7003 for an unknown account and 401 for a bad token.
        val probe = Request.Builder().url(runUrl(accountId)).header("Authorization", "Bearer $token")
            .post("{}".toRequestBody(JSON_TYPE)).build()
        val (code, body) = try { http.newCall(probe).awaitBody() } catch (_: IOException) { return CredentialCheck.Network }
        val errors = (parseObject(body)?.get("errors") as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
        return when {
            code in 200..299 -> CredentialCheck.Ok
            errors.any { it.int("code") == ACCOUNT_NOT_FOUND } || code == 404 -> CredentialCheck.AccountNotFound
            code == 401 || code == 403 -> CredentialCheck.Unauthorized
            code == 400 && errors.any { it.int("code") == BAD_INPUT || it.string("message")?.contains("Bad input") == true } ->
                CredentialCheck.Ok
            else -> CredentialCheck.Error
        }
    }

    /** The HTTP status, or [ACTIVE]/[INACTIVE] for a 2xx whose `result.status` is or is not "active". */
    private suspend fun verifyToken(url: HttpUrl, token: String): Int {
        val request = Request.Builder().url(url).header("Authorization", "Bearer $token").get().build()
        val (code, body) = http.newCall(request).awaitBody()
        if (code !in 200..299) return code
        return if ((parseObject(body)?.get("result") as? JsonObject)?.string("status") == "active") ACTIVE else INACTIVE
    }

    private fun parseObject(body: String?): JsonObject? =
        body?.let { runCatching { json.parseToJsonElement(it) as? JsonObject }.getOrNull() }

    private fun accountUrl(accountId: String) = baseUrl.newBuilder().addPathSegment("accounts").addPathSegment(accountId.trim())

    private fun runUrl(accountId: String) = accountUrl(accountId).addPathSegments("ai/run/$MODEL").build()

    companion object {
        const val DEFAULT_BASE_URL = "https://api.cloudflare.com/client/v4"
        const val MODEL = "@cf/openai/whisper-large-v3-turbo"
        /** Five minutes at 32 kbps is about 1.2 MB; anything far above that is not one of our clips. */
        const val MAX_AUDIO_BYTES = 4L * 1024 * 1024
        private val JSON_TYPE = "application/json".toMediaType()
        private const val ACTIVE = 1
        private const val INACTIVE = 2
        private const val BAD_INPUT = 5006
        private const val ACCOUNT_NOT_FOUND = 7003

        /** Phrases Whisper is known to produce for silence or noise, compared trimmed and case-insensitively. */
        private val SILENCE_PHRASES = listOf(
            "Dziękuję za uwagę.", "Dzięki za obejrzenie.", "Dziękuję za obejrzenie.",
            "Napisy stworzone przez społeczność Amara.org", "Napisy wykonane przez społeczność Amara.org",
            "Thanks for watching!", "Thanks for watching.", "Thank you for watching!", "Thank you for watching.",
            "Thank you.", "Thank you!", "you",
        ).map { it.trimEnd('.', '!').lowercase() }.toSet()

        /** Silence rules from BRIEF.md: little voiced audio, every segment likely silent, or a known hallucination on a short clip. */
        internal fun isSilence(text: String, durationAfterVad: Double?, noSpeechProbs: List<Double>, clipSeconds: Double): Boolean {
            if (text.isBlank()) return true
            if (durationAfterVad != null && durationAfterVad < 0.3) return true
            if (noSpeechProbs.isNotEmpty() && noSpeechProbs.all { it > 0.8 }) return true
            val normalized = text.trim().trimEnd('.', '!').lowercase()
            return clipSeconds < 3.0 && normalized in SILENCE_PHRASES
        }
    }
}

// Safe field access: a field of an unexpected JSON type reads as absent instead of throwing.
private fun JsonObject.primitive(key: String) = this[key] as? JsonPrimitive
private fun JsonObject.string(key: String) = primitive(key)?.takeIf { it.isString }?.content
private fun JsonObject.double(key: String) = primitive(key)?.takeIf { !it.isString }?.doubleOrNull
private fun JsonObject.int(key: String) = primitive(key)?.takeIf { !it.isString }?.intOrNull
private fun JsonObject.boolean(key: String) = primitive(key)?.takeIf { !it.isString }?.booleanOrNull

/**
 * Runs the call and reads its whole body on OkHttp's callback thread. Cancelling the coroutine cancels the call at any
 * point, including while the body is still streaming, which makes the blocked read fail at once.
 */
private suspend fun Call.awaitBody(): Pair<Int, String?> = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onResponse(call: Call, response: Response) {
            val result = try { response.use { it.code to it.body?.string() } } catch (e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(e)
                return
            }
            if (continuation.isActive) continuation.resume(result)
        }
        override fun onFailure(call: Call, e: IOException) {
            if (continuation.isActive) continuation.resumeWithException(e)
        }
    })
}
