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
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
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
    data class Text(val text: String) : TranscriptionResult
    data class Failure(val failure: DictationFailure) : TranscriptionResult
}

/**
 * Cloudflare Workers AI `@cf/openai/whisper-large-v3-turbo`. The audio goes base64-encoded in a JSON body (a raw binary
 * body is rejected). Responses that are silence or a known Whisper silence hallucination become [DictationFailure.NoSpeech].
 * Never logs the token, audio, prompt or transcript.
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
        val body = withContext(Dispatchers.IO) {
            val encoded = Base64.getEncoder().encodeToString(audio.readBytes())
            buildJsonObject {
                put("audio", encoded)
                language.whisperCode?.let { put("language", it) }
                prompt?.takeIf { it.isNotBlank() }?.let { put("initial_prompt", it) }
                put("vad_filter", true)
                put("condition_on_previous_text", false)
            }.toString()
        }
        val request = Request.Builder().url(runUrl(accountId)).header("Authorization", "Bearer $token")
            .post(body.toRequestBody(JSON_TYPE)).build()
        val response = try { http.newCall(request).await() } catch (_: IOException) {
            return TranscriptionResult.Failure(DictationFailure.Network)
        }
        return response.use {
            val text = try { withContext(Dispatchers.IO) { it.body?.string() } } catch (_: IOException) {
                return TranscriptionResult.Failure(DictationFailure.Network)
            }
            when {
                it.code == 401 || it.code == 403 || it.code == 404 -> TranscriptionResult.Failure(DictationFailure.Unauthorized)
                it.code == 429 -> TranscriptionResult.Failure(DictationFailure.RateLimited)
                !it.isSuccessful -> TranscriptionResult.Failure(DictationFailure.Server)
                else -> parseTranscription(text, recordedMs)
            }
        }
    }

    private fun parseTranscription(body: String?, recordedMs: Long): TranscriptionResult {
        val root = parseObject(body) ?: return TranscriptionResult.Failure(DictationFailure.Server)
        if (root["success"]?.jsonPrimitive?.booleanOrNull == false) return TranscriptionResult.Failure(DictationFailure.Server)
        val result = root["result"] as? JsonObject ?: return TranscriptionResult.Failure(DictationFailure.Server)
        val text = (result["text"]?.jsonPrimitive?.contentOrNull ?: return TranscriptionResult.Failure(DictationFailure.Server)).trim()
        val info = result["transcription_info"] as? JsonObject
        val afterVad = info?.get("duration_after_vad")?.jsonPrimitive?.doubleOrNull
        val clipSeconds = info?.get("duration")?.jsonPrimitive?.doubleOrNull ?: (recordedMs / 1000.0)
        val noSpeech = (result["segments"] as? JsonArray)?.mapNotNull {
            (it as? JsonObject)?.get("no_speech_prob")?.jsonPrimitive?.doubleOrNull
        }.orEmpty()
        return if (isSilence(text, afterVad, noSpeech, clipSeconds)) TranscriptionResult.Failure(DictationFailure.NoSpeech)
        else TranscriptionResult.Text(text)
    }

    override suspend fun verify(accountId: String, token: String): CredentialCheck {
        if (accountId.isBlank() || token.isBlank()) return CredentialCheck.MissingCredentials
        val tokenCheck = try {
            val user = verifyToken(baseUrl.newBuilder().addPathSegments("user/tokens/verify").build(), token)
            if (user in 400..499) verifyToken(accountUrl(accountId).addPathSegments("tokens/verify").build(), token) else user
        } catch (_: IOException) { return CredentialCheck.Network }
        when {
            tokenCheck == ACTIVE -> Unit
            tokenCheck in 400..499 || tokenCheck == INACTIVE -> return CredentialCheck.Unauthorized
            else -> return CredentialCheck.Error
        }
        // An empty input reaches the model without being billed: 400 means the account and token can run it.
        val probe = Request.Builder().url(runUrl(accountId)).header("Authorization", "Bearer $token")
            .post("{}".toRequestBody(JSON_TYPE)).build()
        val code = try { http.newCall(probe).await().use { it.code } } catch (_: IOException) { return CredentialCheck.Network }
        return when (code) {
            in 200..299, 400 -> CredentialCheck.Ok
            401, 403 -> CredentialCheck.Unauthorized
            404 -> CredentialCheck.AccountNotFound
            else -> CredentialCheck.Error
        }
    }

    /** The HTTP status, or [ACTIVE]/[INACTIVE] for a 2xx whose `result.status` is or is not "active". */
    private suspend fun verifyToken(url: HttpUrl, token: String): Int {
        val request = Request.Builder().url(url).header("Authorization", "Bearer $token").get().build()
        return http.newCall(request).await().use { response ->
            if (!response.isSuccessful) return@use response.code
            val body = withContext(Dispatchers.IO) { response.body?.string() }
            val status = (parseObject(body)?.get("result") as? JsonObject)?.get("status")?.jsonPrimitive?.contentOrNull
            if (status == "active") ACTIVE else INACTIVE
        }
    }

    private fun parseObject(body: String?): JsonObject? =
        body?.let { runCatching { json.parseToJsonElement(it) as? JsonObject }.getOrNull() }

    private fun accountUrl(accountId: String) = baseUrl.newBuilder().addPathSegment("accounts").addPathSegment(accountId.trim())

    private fun runUrl(accountId: String) = accountUrl(accountId).addPathSegments("ai/run/$MODEL").build()

    companion object {
        const val DEFAULT_BASE_URL = "https://api.cloudflare.com/client/v4"
        const val MODEL = "@cf/openai/whisper-large-v3-turbo"
        private val JSON_TYPE = "application/json".toMediaType()
        private const val ACTIVE = 1
        private const val INACTIVE = 2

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

/** Enqueues the call and suspends until it responds; cancelling the coroutine cancels the call. */
private suspend fun Call.await(): Response = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { runCatching { cancel() } }
    enqueue(object : Callback {
        override fun onResponse(call: Call, response: Response) {
            continuation.resume(response) { _, value, _ -> value.close() }
        }
        override fun onFailure(call: Call, e: IOException) {
            if (!continuation.isCancelled) continuation.resumeWithException(e)
        }
    })
}
