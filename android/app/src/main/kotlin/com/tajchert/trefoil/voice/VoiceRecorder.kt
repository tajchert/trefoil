package com.tajchert.trefoil.voice

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import java.io.File
import kotlin.math.log10

/**
 * One recording session; the dictation controller's seam over [MediaRecorder]. Not thread-safe: the controller calls it
 * only from one single-threaded dispatcher.
 */
interface VoiceRecorder {
    /**
     * Starts recording into [file], stopping by itself after [maxDurationMs] and then calling [onMaxDuration] (on any
     * thread); throws when the microphone cannot be opened.
     */
    fun start(file: File, maxDurationMs: Long, onMaxDuration: () -> Unit)

    /** The input level since the last call, normalized to 0..1 for a meter. */
    fun level(): Float

    /** Stops and finalizes the file; false when nothing valid was recorded. Releases the recorder either way. */
    fun stop(): Boolean

    /** Releases the recorder without finalizing; safe to call more than once. */
    fun release()
}

/** AAC in MPEG-4, mono, 16 kHz, 32 kbps: small enough to upload base64 and what Whisper accepts. */
class MediaVoiceRecorder(private val context: Context) : VoiceRecorder {
    private var recorder: MediaRecorder? = null
    @Volatile private var maxDurationReached = false

    override fun start(file: File, maxDurationMs: Long, onMaxDuration: () -> Unit) {
        check(recorder == null) { "Already recording" }
        file.parentFile?.mkdirs()
        @Suppress("DEPRECATION")
        val created = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(context) else MediaRecorder()
        try {
            created.setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            created.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            created.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            created.setAudioChannels(1)
            created.setAudioSamplingRate(16_000)
            created.setAudioEncodingBitRate(32_000)
            created.setOutputFile(file.absolutePath)
            created.setMaxDuration(maxDurationMs.toInt())
            maxDurationReached = false
            created.setOnInfoListener { _, what, _ ->
                if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) { maxDurationReached = true; onMaxDuration() }
            }
            created.prepare()
            created.start()
        } catch (e: Exception) {
            created.release()
            throw e
        }
        recorder = created
    }

    override fun level(): Float {
        val amplitude = try { recorder?.maxAmplitude ?: 0 } catch (_: Exception) { 0 }
        return normalizedLevel(amplitude)
    }

    override fun stop(): Boolean {
        val active = recorder ?: return false
        recorder = null
        // stop() throws when no valid audio was captured (e.g. stopped right after start); after the duration cap the
        // recorder has already finalized the file, so a failing stop() then still means a usable clip.
        return try { active.stop(); true } catch (_: Exception) { maxDurationReached } finally { active.release() }
    }

    override fun release() {
        val active = recorder ?: return
        recorder = null
        try { active.stop() } catch (_: Exception) {}
        active.release()
    }

    internal companion object {
        /** Maps a 16-bit peak amplitude to 0..1 on a 50 dB scale, so speech fills the meter and room noise barely moves it. */
        fun normalizedLevel(amplitude: Int): Float {
            if (amplitude <= 0) return 0f
            val db = 20 * log10(amplitude.coerceAtMost(32_767) / 32_767.0)
            return ((db + 50) / 50).toFloat().coerceIn(0f, 1f)
        }
    }
}
