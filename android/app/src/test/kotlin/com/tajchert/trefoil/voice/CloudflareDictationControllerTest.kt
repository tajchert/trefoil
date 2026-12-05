package com.tajchert.trefoil.voice

import com.tajchert.trefoil.core.model.DictationLanguage
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class CloudflareDictationControllerTest {
    @get:Rule val temp = TemporaryFolder()

    private class FakeStore(configured: Boolean = true) : VoiceSettingsStore {
        val state = MutableStateFlow(VoiceSettings(accountId = if (configured) "acct" else "", hasToken = configured,
            language = DictationLanguage.Polish))
        override val settings: StateFlow<VoiceSettings> = state
        var tokenReadFails = false
        override suspend fun credentials(): VoiceCredentials? {
            if (tokenReadFails) throw java.io.IOException("unreadable")
            return if (state.value.configured) VoiceCredentials(state.value.accountId, "fake-token") else null
        }
        override suspend fun save(accountId: String, token: String?, language: DictationLanguage, useThreadHints: Boolean) {
            state.value = VoiceSettings(accountId, token?.isNotBlank() ?: state.value.hasToken, language, useThreadHints)
        }
    }

    private class FakeRecorder(private val failStart: Boolean = false, private val finalizes: Boolean = true) : VoiceRecorder {
        var file: File? = null
        var released = false
        var onMaxDuration: (() -> Unit)? = null
        override fun start(file: File, maxDurationMs: Long, onMaxDuration: () -> Unit) {
            this.file = file
            if (failStart) throw IllegalStateException("mic busy")
            file.parentFile?.mkdirs(); file.writeBytes(byteArrayOf(1, 2, 3)); this.onMaxDuration = onMaxDuration
        }
        override fun level() = 0.5f
        override fun stop(): Boolean { released = true; return finalizes }
        override fun release() { released = true }
    }

    private class Call(val audio: File, val language: DictationLanguage, val prompt: String?, val recordedMs: Long, val audioExisted: Boolean)

    private class FakeTranscriber : WhisperTranscriber {
        val calls = mutableListOf<Call>()
        val results = ArrayDeque<CompletableDeferred<TranscriptionResult>>()
        fun respond(result: TranscriptionResult) { results.addLast(CompletableDeferred(result)) }
        override suspend fun transcribe(accountId: String, token: String, audio: File, language: DictationLanguage, prompt: String?, recordedMs: Long): TranscriptionResult {
            calls += Call(audio, language, prompt, recordedMs, audio.exists())
            return results.removeFirst().await()
        }
        var verifyResult = CredentialCheck.Ok
        override suspend fun verify(accountId: String, token: String) = verifyResult
    }

    private inner class Harness(scope: TestScope, val store: FakeStore = FakeStore(), val recorder: FakeRecorder = FakeRecorder()) {
        val transcriber = FakeTranscriber()
        val dir = File(temp.root, "dictation")
        val controller = CloudflareDictationController(
            scope.backgroundScope, store, transcriber, { recorder }, dir, { scope.testScheduler.currentTime },
            StandardTestDispatcher(scope.testScheduler), StandardTestDispatcher(scope.testScheduler),
        )
        val transcripts = mutableListOf<Transcript>()
        init { scope.backgroundScope.launch { controller.transcripts.toList(transcripts) } }
        val state get() = controller.state.value
    }

    @Test fun `records, transcribes and emits a transcript`() = runTest {
        val h = Harness(this)
        h.controller.start("thread:a", "Names: Trefoil.")
        assertEquals(DictationState.Recording("thread:a", 0, 0f), h.state)
        advanceTimeBy(1_250)
        val recording = h.state as DictationState.Recording
        assertEquals(1_200, recording.elapsedMs)
        assertEquals(0.5f, recording.level)

        h.transcriber.respond(TranscriptionResult.Text("Popraw TrefoilViewModel"))
        h.controller.stop()
        assertEquals(DictationState.Transcribing("thread:a"), h.state)
        runCurrent()
        assertEquals(DictationState.Idle, h.state)
        assertEquals(listOf(Transcript("thread:a", "Popraw TrefoilViewModel")), h.transcripts)
        val call = h.transcriber.calls.single()
        assertEquals("Names: Trefoil.", call.prompt)
        assertEquals(DictationLanguage.Polish, call.language)
        assertEquals(1_250, call.recordedMs)
        assertTrue(call.audioExisted)
        assertFalse("audio is deleted after success", call.audio.exists())
    }

    @Test fun `a clip under half a second is too short and never sent`() = runTest {
        val h = Harness(this)
        h.controller.start("t", null)
        advanceTimeBy(300)
        h.controller.stop()
        assertEquals(DictationState.Failed("t", DictationFailure.TooShort, canRetry = false), h.state)
        runCurrent()
        assertTrue(h.transcriber.calls.isEmpty())
        assertFalse(h.recorder.file!!.exists())
    }

    @Test fun `cancel during transcription drops the call and the audio`() = runTest {
        val h = Harness(this)
        h.controller.start("t", null)
        advanceTimeBy(2_000)
        h.transcriber.results.addLast(CompletableDeferred()) // never completes
        h.controller.stop()
        runCurrent()
        assertEquals(1, h.transcriber.calls.size)
        h.controller.cancel()
        assertEquals(DictationState.Idle, h.state)
        runCurrent()
        assertEquals(DictationState.Idle, h.state)
        assertTrue(h.transcripts.isEmpty())
        assertFalse(h.recorder.file!!.exists())
    }

    @Test fun `many transcripts are buffered without drops`() = runTest {
        val h = Harness(this)
        val target = h.controller
        repeat(80) { i ->
            target.start("t$i", null)
            advanceTimeBy(1_000)
            h.transcriber.respond(TranscriptionResult.Text("text $i"))
            target.stop()
            runCurrent()
        }
        val unconsumed = CloudflareDictationController(backgroundScope, FakeStore(), h.transcriber, { FakeRecorder() },
            File(temp.root, "other"), { testScheduler.currentTime }, StandardTestDispatcher(testScheduler), StandardTestDispatcher(testScheduler))
        repeat(80) { i ->
            unconsumed.start("u$i", null)
            advanceTimeBy(1_000)
            h.transcriber.respond(TranscriptionResult.Text("u $i"))
            unconsumed.stop()
            runCurrent()
        }
        assertEquals(80, h.transcripts.size)
        assertEquals(80, unconsumed.transcripts.take(80).toList().size)
    }

    @Test fun `cancel while recording releases the recorder and deletes the audio`() = runTest {
        val h = Harness(this)
        h.controller.start("t", null)
        advanceTimeBy(2_000)
        h.controller.cancel()
        assertEquals(DictationState.Idle, h.state)
        runCurrent()
        assertTrue(h.recorder.released)
        assertFalse(h.recorder.file!!.exists())
        advanceTimeBy(1_000)
        assertEquals(DictationState.Idle, h.state)
    }

    @Test fun `a retryable failure keeps the audio and retry sends it again`() = runTest {
        val h = Harness(this)
        h.controller.start("t", "p")
        advanceTimeBy(2_000)
        h.transcriber.respond(TranscriptionResult.Failure(DictationFailure.Network))
        h.controller.stop()
        runCurrent()
        assertEquals(DictationState.Failed("t", DictationFailure.Network, canRetry = true), h.state)
        assertTrue(h.recorder.file!!.exists())

        h.transcriber.respond(TranscriptionResult.Text("ok"))
        h.controller.retry()
        assertEquals(DictationState.Transcribing("t"), h.state)
        runCurrent()
        assertEquals(DictationState.Idle, h.state)
        assertEquals(listOf(Transcript("t", "ok")), h.transcripts)
        assertEquals(2, h.transcriber.calls.size)
        assertEquals(h.transcriber.calls[0].audio, h.transcriber.calls[1].audio)
        assertEquals("p", h.transcriber.calls[1].prompt)
        assertFalse(h.recorder.file!!.exists())
    }

    @Test fun `turning thread hints off drops the prompt from a retry`() = runTest {
        val h = Harness(this)
        h.controller.start("t", "secret names")
        advanceTimeBy(2_000)
        h.transcriber.respond(TranscriptionResult.Failure(DictationFailure.Network))
        h.controller.stop()
        runCurrent()
        assertEquals("secret names", h.transcriber.calls[0].prompt)

        h.store.state.value = h.store.state.value.copy(useThreadHints = false)
        runCurrent()
        h.store.state.value = h.store.state.value.copy(useThreadHints = true) // turning them back on does not restore it
        runCurrent()
        h.transcriber.respond(TranscriptionResult.Text("ok"))
        h.controller.retry()
        runCurrent()
        assertEquals(null, h.transcriber.calls[1].prompt)
    }

    @Test fun `hints turned off while recording are not sent`() = runTest {
        val h = Harness(this)
        h.controller.start("t", "secret names")
        advanceTimeBy(2_000)
        h.store.state.value = h.store.state.value.copy(useThreadHints = false)
        h.transcriber.respond(TranscriptionResult.Text("ok"))
        h.controller.stop()
        runCurrent()
        assertEquals(null, h.transcriber.calls.single().prompt)
    }

    @Test fun `stop then cancel before finalization still releases the recorder`() = runTest {
        val h = Harness(this)
        h.controller.start("t", null)
        advanceTimeBy(2_000)
        h.controller.stop()
        h.controller.cancel() // before the queued finalization ran
        assertEquals(DictationState.Idle, h.state)
        runCurrent()
        assertTrue(h.recorder.released)
        assertFalse(h.recorder.file!!.exists())
        assertTrue(h.transcriber.calls.isEmpty())
        assertEquals(DictationState.Idle, h.state)
    }

    @Test fun `dismiss deletes kept audio`() = runTest {
        val h = Harness(this)
        h.controller.start("t", null)
        advanceTimeBy(2_000)
        h.transcriber.respond(TranscriptionResult.Failure(DictationFailure.Server))
        h.controller.stop()
        runCurrent()
        assertTrue(h.recorder.file!!.exists())
        h.controller.dismiss()
        assertEquals(DictationState.Idle, h.state)
        runCurrent()
        assertFalse(h.recorder.file!!.exists())
    }

    @Test fun `a non-retryable failure deletes the audio and retry does nothing`() = runTest {
        val h = Harness(this)
        h.controller.start("t", null)
        advanceTimeBy(2_000)
        h.transcriber.respond(TranscriptionResult.Failure(DictationFailure.NoSpeech))
        h.controller.stop()
        runCurrent()
        assertEquals(DictationState.Failed("t", DictationFailure.NoSpeech, canRetry = false), h.state)
        assertFalse(h.recorder.file!!.exists())
        h.controller.retry()
        assertEquals(1, h.transcriber.calls.size)
    }

    @Test fun `recording stops itself after five minutes`() = runTest {
        val h = Harness(this)
        h.controller.start("t", null)
        h.transcriber.results.addLast(CompletableDeferred())
        advanceTimeBy(CloudflareDictationController.MAX_RECORDING_MS - 200)
        assertTrue(h.state is DictationState.Recording)
        advanceTimeBy(300)
        assertEquals(DictationState.Transcribing("t"), h.state)
        h.controller.cancel()
    }

    @Test fun `start is ignored unless idle or failed`() = runTest {
        val h = Harness(this)
        h.controller.start("a", null)
        h.controller.start("b", null)
        assertEquals("a", h.state.target)
        h.controller.cancel()
    }

    @Test fun `unconfigured or broken microphone fails without recording`() = runTest {
        val unconfigured = Harness(this, store = FakeStore(configured = false))
        unconfigured.controller.start("t", null)
        assertEquals(DictationState.Failed("t", DictationFailure.NotConfigured, canRetry = false), unconfigured.state)

        val broken = Harness(this, recorder = FakeRecorder(failStart = true))
        broken.controller.start("t", null)
        runCurrent()
        assertEquals(DictationState.Failed("t", DictationFailure.Recorder, canRetry = false), broken.state)
        broken.controller.start("t", null) // a Failed state accepts a new start
        assertTrue(broken.state is DictationState.Recording)
        runCurrent()
        assertEquals(DictationState.Failed("t", DictationFailure.Recorder, canRetry = false), broken.state)
    }

    @Test fun `a recording that does not finalize is a recorder failure`() = runTest {
        val h = Harness(this, recorder = FakeRecorder(finalizes = false))
        h.controller.start("t", null)
        advanceTimeBy(2_000)
        h.controller.stop()
        runCurrent()
        assertEquals(DictationState.Failed("t", DictationFailure.Recorder, canRetry = false), h.state)
        assertFalse(h.recorder.file!!.exists())
    }

    @Test fun `only audio older than an hour is swept on construction`() = runTest {
        val dir = File(temp.root, "dictation").apply { mkdirs() }
        val stale = File(dir, "dictation-old.m4a").apply { writeBytes(byteArrayOf(1)); setLastModified(1_000) }
        val live = File(dir, "dictation-live.m4a").apply { writeBytes(byteArrayOf(1)) }
        Harness(this)
        runCurrent()
        assertFalse(stale.exists())
        assertTrue("another instance's recent clip survives", live.exists())
    }

    @Test fun `the recorder's own duration cap ends the recording through the stop path`() = runTest {
        val h = Harness(this)
        h.controller.start("t", null)
        advanceTimeBy(2_000)
        h.transcriber.results.addLast(CompletableDeferred())
        h.recorder.onMaxDuration!!.invoke()
        h.recorder.onMaxDuration!!.invoke() // idempotent
        runCurrent()
        assertEquals(DictationState.Transcribing("t"), h.state)
        assertEquals(1, h.transcriber.calls.size)
        h.controller.stop() // no-op once transcribing
        assertEquals(DictationState.Transcribing("t"), h.state)
        h.controller.cancel()
    }

    @Test fun `stop before the microphone opened is too short and cleans up`() = runTest {
        val h = Harness(this)
        h.controller.start("t", null)
        h.controller.stop()
        assertEquals(DictationState.Failed("t", DictationFailure.TooShort, canRetry = false), h.state)
        runCurrent()
        assertTrue(h.recorder.released)
        assertFalse(h.recorder.file!!.exists())
    }

    @Test fun `local errors while sending become a typed failure`() = runTest {
        val h = Harness(this)
        h.controller.start("t", null)
        advanceTimeBy(2_000)
        h.store.tokenReadFails = true
        h.controller.stop()
        runCurrent()
        assertEquals(DictationState.Failed("t", DictationFailure.Recorder, canRetry = false), h.state)
        assertTrue(h.transcriber.calls.isEmpty())
    }

    @Test fun `verify uses the stored credentials`() = runTest {
        val h = Harness(this)
        h.transcriber.verifyResult = CredentialCheck.AccountNotFound
        assertEquals(CredentialCheck.AccountNotFound, h.controller.verifyCredentials())
        val missing = Harness(this, store = FakeStore(configured = false))
        assertEquals(CredentialCheck.MissingCredentials, missing.controller.verifyCredentials())
    }
}
