package com.tajchert.trefoil.voice

import com.tajchert.trefoil.core.model.DictationLanguage
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Records with a [VoiceRecorder], transcribes with a [WhisperTranscriber] and emits [Transcript]s.
 *
 * Call its public functions from the [scope]'s thread (the main thread in the app); state changes happen there. Every
 * recorder call runs on [recorderDispatcher], a single thread, so `MediaRecorder` setup and teardown never block the UI.
 * Manual stop, the 5-minute cap (the UI ticker and the recorder's own max duration) and cancel all end a recording through
 * one idempotent path. Audio lives in [audioDir] only while it may still be sent: it is deleted on success, cancel, dismiss
 * and non-retryable failures; clips older than an hour (left by a killed process) go on construction.
 * Needs only internet, not the T3 connection. Never logs audio, prompts, transcripts or the token.
 */
class CloudflareDictationController(
    private val scope: CoroutineScope,
    private val store: VoiceSettingsStore,
    private val transcriber: WhisperTranscriber,
    private val recorderFactory: () -> VoiceRecorder,
    private val audioDir: File,
    private val clock: () -> Long,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val recorderDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
    wallClock: () -> Long = System::currentTimeMillis,
) : DictationController {
    private val _state = MutableStateFlow<DictationState>(DictationState.Idle)
    override val state: StateFlow<DictationState> = _state.asStateFlow()
    override val settings: StateFlow<VoiceSettings> = store.settings
    /** Unlimited: transcripts are rare and small, and none may be dropped. */
    private val results = Channel<Transcript>(Channel.UNLIMITED)
    override val transcripts: Flow<Transcript> = results.receiveAsFlow()

    /** Recorder releases and file deletions; outlives [scope] so teardown in [close] still runs. */
    private val cleanup = CoroutineScope(SupervisorJob() + recorderDispatcher)

    /** A clip being sent or kept for retry; [prompt] is cleared when the user turns thread hints off. */
    private class Clip(val target: String, val file: File, var prompt: String?, val recordedMs: Long)

    /** One recording, from opening the microphone until [finish]. */
    private class Session(val target: String, val file: File, var prompt: String?, val recorder: VoiceRecorder) {
        /** [clock] time the recorder started; null while the microphone is still opening. */
        var startedAt: Long? = null
        var ticker: Job? = null
    }

    private var session: Session? = null
    private var transcription: Job? = null
    private var kept: Clip? = null

    init {
        val cutoff = wallClock() - STALE_AFTER_MS
        scope.launch(ioDispatcher) {
            audioDir.listFiles()?.filter { it.name.startsWith(FILE_PREFIX) && it.lastModified() < cutoff }?.forEach { it.delete() }
        }
        // Turning thread hints off also drops the prompts of the recording and of a clip kept for retry.
        scope.launch {
            settings.collect { if (!it.useThreadHints) { session?.prompt = null; kept?.prompt = null } }
        }
    }

    override fun start(target: String, prompt: String?) {
        val current = _state.value
        if (current !is DictationState.Idle && current !is DictationState.Failed) return
        discardKept()
        if (!settings.value.configured) {
            _state.value = DictationState.Failed(target, DictationFailure.NotConfigured, canRetry = false)
            return
        }
        val s = Session(target, File(audioDir, "$FILE_PREFIX${UUID.randomUUID()}.m4a"), prompt, recorderFactory())
        session = s
        _state.value = DictationState.Recording(target, elapsedMs = 0, level = 0f)
        scope.launch {
            val started = try {
                withContext(recorderDispatcher) {
                    s.recorder.start(s.file, MAX_RECORDING_MS) { scope.launch { finish(s, keep = true) } }
                }
                true
            } catch (e: CancellationException) { throw e } catch (_: Exception) { false }
            when {
                session !== s -> releaseAndDelete(s) // stopped or cancelled while the microphone was opening
                !started -> {
                    session = null
                    _state.value = DictationState.Failed(target, DictationFailure.Recorder, canRetry = false)
                    releaseAndDelete(s)
                }
                else -> {
                    val startedAt = clock().also { s.startedAt = it }
                    s.ticker = scope.launch { tick(s, startedAt) }
                }
            }
        }
    }

    private suspend fun tick(s: Session, startedAt: Long) {
        while (session === s) {
            delay(TICK_MS)
            val level = withContext(recorderDispatcher) { s.recorder.level() }
            if (session !== s) return
            val elapsed = clock() - startedAt
            _state.value = DictationState.Recording(s.target, elapsed, level)
            if (elapsed >= MAX_RECORDING_MS) { finish(s, keep = true); return }
        }
    }

    override fun stop() {
        if (_state.value !is DictationState.Recording) return
        session?.let { finish(it, keep = true) }
    }

    override fun cancel() {
        when (_state.value) {
            is DictationState.Recording -> session?.let { finish(it, keep = false) }
            is DictationState.Transcribing -> {
                transcription?.cancel()
                transcription = null
                discardKept()
            }
            is DictationState.Failed -> discardKept()
            DictationState.Idle -> return
        }
        _state.value = DictationState.Idle
    }

    override fun retry() {
        val failed = _state.value as? DictationState.Failed ?: return
        val clip = kept
        if (!failed.canRetry || clip == null || !clip.file.exists()) return
        _state.value = DictationState.Transcribing(clip.target)
        transcription = scope.launch { send(clip) }
    }

    override fun dismiss() {
        if (_state.value !is DictationState.Failed) return
        discardKept()
        _state.value = DictationState.Idle
    }

    override suspend fun saveSettings(accountId: String, token: String?, language: DictationLanguage, useThreadHints: Boolean) =
        store.save(accountId, token, language, useThreadHints)

    override suspend fun verifyCredentials(): CredentialCheck {
        val credentials = store.credentials() ?: return CredentialCheck.MissingCredentials
        return transcriber.verify(credentials.accountId, credentials.token)
    }

    /** Stops any recording and drops in-flight work and audio; for the owner's teardown (the scope may already be cancelled). */
    fun close() {
        session?.let { s ->
            session = null
            s.ticker?.cancel()
            releaseAndDelete(s)
        }
        transcription?.cancel()
        transcription = null
        discardKept()
        _state.value = DictationState.Idle
    }

    /** The one way a recording ends: manual stop, either 5-minute cap, or cancel ([keep] false). Idempotent per session. */
    private fun finish(s: Session, keep: Boolean) {
        if (session !== s) return
        session = null
        s.ticker?.cancel()
        val startedAt = s.startedAt
        val elapsed = startedAt?.let { clock() - it } ?: 0L
        when {
            !keep -> {
                _state.value = DictationState.Idle
                releaseAndDelete(s)
            }
            startedAt == null || elapsed < MIN_RECORDING_MS -> {
                _state.value = DictationState.Failed(s.target, DictationFailure.TooShort, canRetry = false)
                releaseAndDelete(s)
            }
            else -> {
                val clip = Clip(s.target, s.file, s.prompt, elapsed)
                kept = clip
                _state.value = DictationState.Transcribing(s.target)
                // In the cleanup scope: a cancel before or during finalization must not skip the recorder's stop and release.
                val finalized = cleanup.async { runCatching { s.recorder.stop() }.getOrDefault(false) }
                transcription = scope.launch {
                    if (finalized.await()) send(clip) else complete(clip, TranscriptionResult.Failure(DictationFailure.Recorder))
                }
            }
        }
    }

    private suspend fun send(clip: Clip) {
        val result = try {
            val credentials = store.credentials()
            if (credentials == null) TranscriptionResult.Failure(DictationFailure.NotConfigured)
            else {
                // Checked at every upload, retries included: hints turned off since the recording started are not sent.
                val prompt = clip.prompt.takeIf { settings.value.useThreadHints }
                transcriber.transcribe(credentials.accountId, credentials.token, clip.file, settings.value.language, prompt, clip.recordedMs)
            }
        } catch (e: CancellationException) { throw e } catch (_: Exception) {
            TranscriptionResult.Failure(DictationFailure.Recorder)
        }
        complete(clip, result)
    }

    private fun complete(clip: Clip, result: TranscriptionResult) {
        if (kept !== clip) return // cancelled or superseded meanwhile
        transcription = null
        when (result) {
            is TranscriptionResult.Text -> {
                discardKept()
                _state.value = DictationState.Idle
                results.trySend(Transcript(clip.target, result.text))
            }
            is TranscriptionResult.Failure -> {
                val retryable = result.failure in RETRYABLE
                if (!retryable) discardKept()
                _state.value = DictationState.Failed(clip.target, result.failure, canRetry = retryable)
            }
        }
    }

    private fun releaseAndDelete(s: Session) {
        cleanup.launch { runCatching { s.recorder.release() }; s.file.delete() }
    }

    /** Deletes kept audio after any recorder work still finalizing it on the same single thread. */
    private fun discardKept() {
        val file = kept?.file ?: return
        kept = null
        cleanup.launch { file.delete() }
    }

    companion object {
        const val MIN_RECORDING_MS = 500L
        const val MAX_RECORDING_MS = 5 * 60 * 1000L
        const val TICK_MS = 100L
        internal const val STALE_AFTER_MS = 60 * 60 * 1000L
        internal const val FILE_PREFIX = "dictation-"
        private val RETRYABLE = setOf(DictationFailure.Network, DictationFailure.RateLimited, DictationFailure.Server)
    }
}
