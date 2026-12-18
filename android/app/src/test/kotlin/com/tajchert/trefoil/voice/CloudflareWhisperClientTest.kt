package com.tajchert.trefoil.voice

import com.tajchert.trefoil.core.model.DictationLanguage
import java.io.File
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CloudflareWhisperClientTest {
    @get:Rule val temp = TemporaryFolder()
    private val server = MockWebServer()
    private lateinit var client: CloudflareWhisperClient
    private lateinit var audio: File
    private val audioBytes = byteArrayOf(0, 1, 2, 3, 127, -128, -1, 42)

    @Before fun setUp() {
        server.start()
        client = CloudflareWhisperClient(OkHttpClient(), server.url("/client/v4"))
        audio = temp.newFile("dictation-1.m4a").apply { writeBytes(audioBytes) }
    }

    @After fun tearDown() = server.shutdown()

    private fun transcribe(language: DictationLanguage = DictationLanguage.Auto, prompt: String? = "Names: TrefoilViewModel.", recordedMs: Long = 4_000) =
        runBlocking { client.transcribe("acct123", FAKE_TOKEN, audio, language, prompt, recordedMs) }

    private fun success(text: String, afterVad: Double = 2.0, duration: Double = 2.4, noSpeech: List<Double> = listOf(0.01)) =
        MockResponse().setBody(
            """{"success":true,"result":{"text":${Json.encodeToString(String.serializer(), text)},
            "transcription_info":{"language":"pl","duration":$duration,"duration_after_vad":$afterVad},
            "segments":[${noSpeech.joinToString { """{"no_speech_prob":$it}""" }}],"word_count":3,"vtt":""}}"""
        )

    @Test fun `sends base64 audio as JSON with prompt and without language for Auto`() {
        server.enqueue(success(" Popraw TrefoilViewModel"))
        assertEquals(TranscriptionResult.Text("Popraw TrefoilViewModel"), transcribe())
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/client/v4/accounts/acct123/ai/run/@cf/openai/whisper-large-v3-turbo", request.path)
        assertEquals("Bearer $FAKE_TOKEN", request.getHeader("Authorization"))
        assertEquals("application/json; charset=utf-8", request.getHeader("Content-Type"))
        val body = Json.parseToJsonElement(request.body.readUtf8()) as JsonObject
        assertEquals(Base64.getEncoder().encodeToString(audioBytes), body["audio"]!!.jsonPrimitive.content)
        assertEquals("Names: TrefoilViewModel.", body["initial_prompt"]!!.jsonPrimitive.content)
        assertEquals(true, body["vad_filter"]!!.jsonPrimitive.boolean)
        assertEquals(false, body["condition_on_previous_text"]!!.jsonPrimitive.boolean)
        assertNull(body["language"])
    }

    @Test fun `forced language is sent and a null prompt is omitted`() {
        server.enqueue(success("cześć"))
        transcribe(DictationLanguage.Polish, prompt = null)
        val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()) as JsonObject
        assertEquals("pl", body["language"]!!.jsonPrimitive.content)
        assertFalse(body.containsKey("initial_prompt"))
    }

    @Test fun `maps HTTP errors to failures`() {
        val expected = mapOf(
            401 to DictationFailure.Unauthorized, 403 to DictationFailure.Unauthorized, 404 to DictationFailure.Unauthorized,
            429 to DictationFailure.RateLimited, 500 to DictationFailure.Server, 503 to DictationFailure.Server,
        )
        for ((code, failure) in expected) {
            server.enqueue(MockResponse().setResponseCode(code).setBody("""{"success":false,"errors":[{"code":1,"message":"x"}]}"""))
            assertEquals("HTTP $code", TranscriptionResult.Failure(failure), transcribe())
        }
    }

    @Test fun `malformed or unsuccessful bodies are server failures`() {
        server.enqueue(MockResponse().setBody("not json"))
        assertEquals(TranscriptionResult.Failure(DictationFailure.Server), transcribe())
        server.enqueue(MockResponse().setBody("""{"success":false,"errors":[]}"""))
        assertEquals(TranscriptionResult.Failure(DictationFailure.Server), transcribe())
        server.enqueue(MockResponse().setBody("""{"success":true,"result":{}}"""))
        assertEquals(TranscriptionResult.Failure(DictationFailure.Server), transcribe())
    }

    @Test fun `unreachable server is a network failure`() {
        server.shutdown()
        assertEquals(TranscriptionResult.Failure(DictationFailure.Network), transcribe())
    }

    @Test fun `silence becomes NoSpeech`() {
        server.enqueue(success("Something", afterVad = 0.1))
        assertEquals(TranscriptionResult.Failure(DictationFailure.NoSpeech), transcribe())
        server.enqueue(success("Something", noSpeech = listOf(0.9, 0.95)))
        assertEquals(TranscriptionResult.Failure(DictationFailure.NoSpeech), transcribe())
        server.enqueue(success("  "))
        assertEquals(TranscriptionResult.Failure(DictationFailure.NoSpeech), transcribe())
        server.enqueue(success(" Thanks for watching!", duration = 2.0))
        assertEquals(TranscriptionResult.Failure(DictationFailure.NoSpeech), transcribe())
        server.enqueue(success("Napisy stworzone przez społeczność Amara.org", duration = 1.5))
        assertEquals(TranscriptionResult.Failure(DictationFailure.NoSpeech), transcribe())
    }

    @Test fun `known silence phrase in a long clip is kept`() {
        server.enqueue(success("Thank you.", duration = 6.0))
        assertEquals(TranscriptionResult.Text("Thank you."), transcribe())
        server.enqueue(success("Something", noSpeech = listOf(0.9, 0.2)))
        assertEquals(TranscriptionResult.Text("Something"), transcribe())
    }

    @Test fun `verify checks the user token then probes the model`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"success":true,"result":{"status":"active"}}"""))
        server.enqueue(MockResponse().setResponseCode(400).setBody(BAD_INPUT_BODY))
        assertEquals(CredentialCheck.Ok, client.verify("acct123", FAKE_TOKEN))
        assertEquals("/client/v4/user/tokens/verify", server.takeRequest().path)
        val probe = server.takeRequest()
        assertEquals("/client/v4/accounts/acct123/ai/run/@cf/openai/whisper-large-v3-turbo", probe.path)
        assertEquals("{}", probe.body.readUtf8())
    }

    @Test fun `verify falls back to the account token endpoint`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setBody("""{"success":true,"result":{"status":"active"}}"""))
        server.enqueue(MockResponse().setResponseCode(404).setBody(NO_ACCOUNT_BODY))
        assertEquals(CredentialCheck.AccountNotFound, client.verify("acct123", FAKE_TOKEN))
        server.takeRequest()
        assertEquals("/client/v4/accounts/acct123/tokens/verify", server.takeRequest().path)
    }

    @Test fun `verify reports bad tokens, inactive tokens and missing input`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(401))
        assertEquals(CredentialCheck.Unauthorized, client.verify("acct123", FAKE_TOKEN))
        server.enqueue(MockResponse().setBody("""{"success":true,"result":{"status":"disabled"}}"""))
        assertEquals(CredentialCheck.Unauthorized, client.verify("acct123", FAKE_TOKEN))
        server.enqueue(MockResponse().setBody("""{"success":true,"result":{"status":"active"}}"""))
        server.enqueue(MockResponse().setResponseCode(403))
        assertEquals(CredentialCheck.Unauthorized, client.verify("acct123", FAKE_TOKEN))
        assertEquals(CredentialCheck.MissingCredentials, client.verify(" ", FAKE_TOKEN))
    }

    @Test fun `verify accepts only the bad-input 400 as a reachable model`() = runBlocking {
        server.enqueue(MockResponse().setBody(ACTIVE_BODY))
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"success":false,"errors":[{"code":8001,"message":"AiError: Invalid input"}]}"""))
        assertEquals(CredentialCheck.Error, client.verify("acct123", FAKE_TOKEN))
        server.enqueue(MockResponse().setBody(ACTIVE_BODY))
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"success":false,"errors":[{"code":"x","message":{"a":1}}]}"""))
        assertEquals(CredentialCheck.Error, client.verify("acct123", FAKE_TOKEN))
        server.enqueue(MockResponse().setBody(ACTIVE_BODY))
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"success":false,"errors":[{"code":10000,"message":"Authentication error"}]}"""))
        assertEquals(CredentialCheck.Unauthorized, client.verify("acct123", FAKE_TOKEN))
        server.enqueue(MockResponse().setBody(ACTIVE_BODY))
        server.enqueue(MockResponse().setResponseCode(403).setBody(NO_ACCOUNT_BODY))
        assertEquals(CredentialCheck.AccountNotFound, client.verify("acct123", FAKE_TOKEN))
    }

    @Test fun `wrong-typed JSON fields read as absent instead of throwing`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"success":true,"result":{"text":{"nested":1}}}"""))
        assertEquals(TranscriptionResult.Failure(DictationFailure.Server), transcribe())
        server.enqueue(MockResponse().setBody("""{"success":"yes","result":{"text":"Hello there","transcription_info":{"duration":"2","duration_after_vad":{}},"segments":[{"no_speech_prob":"0.9"},7]}}"""))
        assertEquals(TranscriptionResult.Text("Hello there"), transcribe())
        server.enqueue(MockResponse().setBody("""{"success":true,"result":[1,2]}"""))
        assertEquals(TranscriptionResult.Failure(DictationFailure.Server), transcribe())
        server.enqueue(MockResponse().setBody("""{"success":true,"result":{"status":{"active":true}}}"""))
        assertEquals(CredentialCheck.Unauthorized, client.verify("acct123", FAKE_TOKEN))
    }

    @Test fun `malformed tokens never reach a header`() = runBlocking {
        assertEquals("abc-DEF_123", normalizeApiToken(" abc-DEF_123\n"))
        assertEquals("abcdef", normalizeApiToken("abc\r\ndef"))
        assertNull(normalizeApiToken("abc\u0001def"))
        assertNull(normalizeApiToken("zażółć"))
        assertNull(normalizeApiToken("  "))
        assertEquals(TranscriptionResult.Failure(DictationFailure.Unauthorized),
            client.transcribe("acct123", "abc\ndef", audio, DictationLanguage.Auto, null, 4_000))
        assertEquals(CredentialCheck.Unauthorized, client.verify("acct123", "abc\ndef"))
        assertEquals(0, server.requestCount)
    }

    @Test fun `missing or oversized audio is a recorder failure`() {
        audio.writeBytes(ByteArray((CloudflareWhisperClient.MAX_AUDIO_BYTES + 1).toInt()))
        assertEquals(TranscriptionResult.Failure(DictationFailure.Recorder), transcribe())
        audio.delete()
        assertEquals(TranscriptionResult.Failure(DictationFailure.Recorder), transcribe())
        assertEquals(0, server.requestCount)
    }

    @Test fun `cancelling while the body is still streaming cancels the call`() = runBlocking {
        val base = OkHttpClient()
        val stalling = CloudflareWhisperClient(base, server.url("/client/v4"))
        server.enqueue(success("x".repeat(10_000)).throttleBody(16, 10, TimeUnit.SECONDS))
        val job = launch(Dispatchers.IO) { stalling.transcribe("acct123", FAKE_TOKEN, audio, DictationLanguage.Auto, null, 4_000) }
        server.takeRequest(5, TimeUnit.SECONDS)
        Thread.sleep(300) // headers are in, the body is stalled
        val cancelledAt = System.nanoTime()
        withTimeout(30_000) { job.cancelAndJoin() }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (base.dispatcher.runningCallsCount() > 0 && System.nanoTime() < deadline) Thread.sleep(20)
        assertEquals("the OkHttp call stops reading", 0, base.dispatcher.runningCallsCount())
        assertTrue(System.nanoTime() - cancelledAt < TimeUnit.SECONDS.toNanos(3))
    }

    @Test fun `verify reports network failures`() = runBlocking {
        server.shutdown()
        assertEquals(CredentialCheck.Network, client.verify("acct123", FAKE_TOKEN))
    }

    @Test fun `level is normalized to a 50 dB scale`() {
        assertEquals(0f, MediaVoiceRecorder.normalizedLevel(0))
        assertEquals(1f, MediaVoiceRecorder.normalizedLevel(32_767))
        assertEquals(0f, MediaVoiceRecorder.normalizedLevel(50))
        assertEquals(0.4f, MediaVoiceRecorder.normalizedLevel(1_036), 0.01f)
    }

    private companion object {
        const val FAKE_TOKEN = "fake-test-token"
        const val ACTIVE_BODY = """{"success":true,"result":{"status":"active"}}"""
        // Bodies observed live on 2026-12-05 (see BRIEF.md review notes).
        const val BAD_INPUT_BODY = """{"success":false,"errors":[{"code":5006,"message":"AiError: Bad input: required properties at '/' are 'audio'"}]}"""
        const val NO_ACCOUNT_BODY = """{"success":false,"errors":[{"code":7003,"message":"Could not route to /accounts/acct123/ai/run, perhaps your object identifier is invalid?"}]}"""
    }
}
