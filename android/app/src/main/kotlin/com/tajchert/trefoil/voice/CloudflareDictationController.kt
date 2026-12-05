package com.tajchert.trefoil.voice

import com.tajchert.trefoil.core.model.DictationLanguage
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Records with a [VoiceRecorder], transcribes with a [WhisperTranscriber] and emits [Transcript]s. Call its public
 * functions from the [scope]'s thread (the main thread in the app). Audio lives in [audioDir] only while it may still
 * be sent: it is deleted on success, cancel, dismiss and non-retryable failures, and stale files go on construction.
 * Needs only internet, not the T3 connection. Never logs audio, prompts, transcripts or the token.
 */
class CloudflareDictationController(
    private val scope: CoroutineScope,
    private val store: VoiceSettingsStore,
    private val transcriber: WhisperTranscriber,
    private val recorderFactory: () -> VoiceRecorder,
    private val audioDir: File,
    private val clock: () -> Long,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : DictationController {
    private val _state = MutableStateFlow<DictationState>(DictationState.Idle)
    override val state: StateFlow<DictationState> = _state.asStateFlow()
    override val settings: StateFlow<VoiceSettings> = store.settings
    private val results = Channel<Transcript>(Channel.BUFFERED)
    override val transcripts: Flow<Transcript> = results.receiveAsFlow()

    /** A clip waiting to be sent, being sent, or kept for retry. */
    private class Clip(val target: String, val file: File, val prompt: String?, val recordedMs: Long)

    private var recorder: VoiceRecorder? = null
    private var recordingFile: File? = null
    private var recordingPrompt: String? = null
    private var recordingStartedAt = 0L
    private var ticker: Job? = null
    private var transcription: Job? = null
    private var kept: Clip? = null

    init {
        // Audio left by an earlier process (killed mid-recording or with a kept retry) is never sent; clips of this one are newer.
        val constructedAt = System.currentTimeMillis()
        scope.launch(ioDispatcher) {
            audioDir.listFiles()?.filter { it.name.startsWith(FILE_PREFIX) && it.lastModified() < constructedAt }?.forEach { it.delete() }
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
        val file = File(audioDir, "$FILE_PREFIX${System.currentTimeMillis()}.m4a")
        val created = recorderFactory()
        try {
            created.start(file)
        } catch (_: Exception) {
            created.release()
            file.delete()
            _state.value = DictationState.Failed(target, DictationFailure.Recorder, canRetry = false)
            return
        }
        recorder = created
        recordingFile = file
        recordingPrompt = prompt
        recordingStartedAt = clock()
        _state.value = DictationState.Recording(target, elapsedMs = 0, level = 0f)
        ticker = scope.launch {
            while (isActive) {
                delay(TICK_MS)
                val elapsed = clock() - recordingStartedAt
                val recording = _state.value as? DictationState.Recording ?: break
                _state.value = recording.copy(elapsedMs = elapsed, level = recorder?.level() ?: 0f)
                if (elapsed >= MAX_RECORDING_MS) { stop(); break }
            }
        }
    }

    override fun stop() {
        val recording = _state.value as? DictationState.Recording ?: return
        val elapsed = clock() - recordingStartedAt
        val file = recordingFile
        val prompt = recordingPrompt
        val finalized = endRecording()
        when {
            file == null -> _state.value = DictationState.Idle
            elapsed < MIN_RECORDING_MS -> {
                file.delete()
                _state.value = DictationState.Failed(recording.target, DictationFailure.TooShort, canRetry = false)
            }
            !finalized -> {
                file.delete()
                _state.value = DictationState.Failed(recording.target, DictationFailure.Recorder, canRetry = false)
            }
            else -> transcribe(Clip(recording.target, file, prompt, elapsed))
        }
    }

    override fun cancel() {
        when (_state.value) {
            is DictationState.Recording -> {
                val file = recordingFile
                endRecording(finalize = false)
                file?.delete()
            }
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
        transcribe(clip)
    }

    override fun dismiss() {
        if (_state.value !is DictationState.Failed) return
        discardKept()
        _state.value = DictationState.Idle
    }

    override suspend fun saveSettings(accountId: String, token: String?, language: DictationLanguage, useThreadHints: Boolean) =
        store.save(accountId, token, language, useThreadHints)

    override suspend fun verifyCredentials(): CredentialCheck {
        val accountId = settings.value.accountId
        val token = store.token()
        if (accountId.isBlank() || token == null) return CredentialCheck.MissingCredentials
        return transcriber.verify(accountId, token)
    }

    /** Stops any recording and drops in-flight work and audio; for the owner's teardown (the scope may already be cancelled). */
    fun close() {
        val file = recordingFile
        endRecording(finalize = false)
        file?.delete()
        transcription?.cancel()
        transcription = null
        discardKept()
        _state.value = DictationState.Idle
    }

    private fun transcribe(clip: Clip) {
        kept = clip
        _state.value = DictationState.Transcribing(clip.target)
        transcription = scope.launch {
            val current = settings.value
            val token = store.token()
            val result = if (!current.configured || token == null) TranscriptionResult.Failure(DictationFailure.NotConfigured)
            else transcriber.transcribe(current.accountId, token, clip.file, current.language, clip.prompt, clip.recordedMs)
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
    }

    /** Ends the recorder session; returns whether the file was finalized. */
    private fun endRecording(finalize: Boolean = true): Boolean {
        ticker?.cancel()
        ticker = null
        val active = recorder ?: return false
        recorder = null
        recordingFile = null
        recordingPrompt = null
        return if (finalize) active.stop() else { active.release(); false }
    }

    private fun discardKept() {
        kept?.file?.delete()
        kept = null
    }

    companion object {
        const val MIN_RECORDING_MS = 500L
        const val MAX_RECORDING_MS = 5 * 60 * 1000L
        const val TICK_MS = 100L
        internal const val FILE_PREFIX = "dictation-"
        private val RETRYABLE = setOf(DictationFailure.Network, DictationFailure.RateLimited, DictationFailure.Server)
    }
}
