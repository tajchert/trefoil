package com.tajchert.trefoil.voice

import com.tajchert.trefoil.core.model.DictationLanguage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow

/**
 * Voice dictation: record in the app, transcribe with Cloudflare Workers AI Whisper, insert into a composer.
 * Audio, prompts, transcripts and the API token are never logged.
 */
interface DictationController {
    val state: StateFlow<DictationState>
    val settings: StateFlow<VoiceSettings>

    /** One-shot results; each is delivered once, to whoever collects first. */
    val transcripts: Flow<Transcript>

    /**
     * Starts recording for the composer identified by [target] (an opaque key the UI chooses, e.g. the
     * composer draft key's string form). The caller has already been granted RECORD_AUDIO.
     * [prompt] is the Whisper initial_prompt from buildTranscriptionPrompt, or null.
     * Ignored unless the state is Idle or Failed.
     */
    fun start(target: String, prompt: String?)

    /** Stops recording and transcribes; ends in Idle (and a [Transcript]) or Failed. */
    fun stop()

    /** Discards the recording or the in-flight transcription and its audio; back to Idle. */
    fun cancel()

    /** Re-sends the kept audio of a Failed state whose canRetry is true. */
    fun retry()

    /** Clears a Failed state and deletes any kept audio. */
    fun dismiss()

    /**
     * Saves settings. A null [token] keeps the stored token, a blank one deletes it.
     * Secrets are stored encrypted; account id and preferences may use plain preferences.
     */
    suspend fun saveSettings(accountId: String, token: String?, language: DictationLanguage, useThreadHints: Boolean)

    /** Checks the stored account id and token against Cloudflare without sending audio. */
    suspend fun verifyCredentials(): CredentialCheck
}

data class VoiceSettings(
    val accountId: String = "",
    val hasToken: Boolean = false,
    val language: DictationLanguage = DictationLanguage.Auto,
    val useThreadHints: Boolean = true,
) {
    val configured: Boolean get() = accountId.isNotBlank() && hasToken
}

sealed interface DictationState {
    /** The composer target the current recording or transcription belongs to, if any. */
    val target: String? get() = null

    data object Idle : DictationState

    /** [level] is the recent input level normalized to 0..1 for a meter; [elapsedMs] since recording started. */
    data class Recording(override val target: String, val elapsedMs: Long, val level: Float) : DictationState

    data class Transcribing(override val target: String) : DictationState

    data class Failed(override val target: String, val failure: DictationFailure, val canRetry: Boolean) : DictationState
}

enum class DictationFailure {
    NotConfigured,
    Unauthorized,
    Network,
    RateLimited,
    Server,
    /** Recording shorter than the minimum or with no audible input. */
    TooShort,
    /** Whisper returned no speech (or only a known silence hallucination). */
    NoSpeech,
    /** The microphone could not be opened or recording failed. */
    Recorder,
}

data class Transcript(val target: String, val text: String)

enum class CredentialCheck { Ok, MissingCredentials, Unauthorized, AccountNotFound, Network, Error }

/** Inert controller for previews, screenshot tests and before the real one is wired. */
object NoopDictationController : DictationController {
    private val idle = MutableStateFlow<DictationState>(DictationState.Idle)
    private val noSettings = MutableStateFlow(VoiceSettings())
    override val state: StateFlow<DictationState> = idle.asStateFlow()
    override val settings: StateFlow<VoiceSettings> = noSettings.asStateFlow()
    override val transcripts: Flow<Transcript> = emptyFlow()
    override fun start(target: String, prompt: String?) = Unit
    override fun stop() = Unit
    override fun cancel() = Unit
    override fun retry() = Unit
    override fun dismiss() = Unit
    override suspend fun saveSettings(accountId: String, token: String?, language: DictationLanguage, useThreadHints: Boolean) = Unit
    override suspend fun verifyCredentials(): CredentialCheck = CredentialCheck.MissingCredentials
}
