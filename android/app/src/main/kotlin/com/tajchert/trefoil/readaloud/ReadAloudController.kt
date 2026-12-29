package com.tajchert.trefoil.readaloud

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** What the read-aloud button shows: [speakingId] is the message being read, [unavailable] means the device has no working speech engine. */
data class ReadAloudState(val speakingId: String? = null, val unavailable: Boolean = false)

/** The part of a speech engine the controller needs; [AndroidSpeechEngine] is the on-device `TextToSpeech`, tests use a fake. */
interface SpeechEngine {
    /** Longest piece the engine takes in one call. */
    val maxChars: Int
    /** Queues [chunks]; [onFinished] gets true after the last one was spoken, false on an engine error. Never called after [stop] of this speak. */
    fun speak(chunks: List<String>, onFinished: (ok: Boolean) -> Unit)
    fun stop()
    fun shutdown()
}

/**
 * Reads assistant messages aloud with the device's own speech engine. One message at a time; a second tap on the speaking
 * message stops it. The text is handed to the local engine only: it is never logged, stored or sent anywhere by this app.
 * [engineFactory] is called lazily on the first read so a device that never reads aloud never starts an engine.
 */
class ReadAloudController(private val engineFactory: () -> SpeechEngine?) {
    private val flow = MutableStateFlow(ReadAloudState())
    val state: StateFlow<ReadAloudState> get() = flow
    private var engine: SpeechEngine? = null
    private var session = 0

    /** Starts reading [markdown] as message [id], or stops when [id] is already being read. */
    @Synchronized
    fun toggle(id: String, markdown: String) {
        if (flow.value.speakingId == id) { stop(); return }
        stop()
        val speech = SpeechText.toSpeech(markdown)
        if (speech.isEmpty()) return
        val e = engine ?: engineFactory()?.also { engine = it }
        if (e == null) { flow.value = ReadAloudState(unavailable = true); return }
        val mine = ++session
        flow.value = ReadAloudState(speakingId = id)
        e.speak(SpeechText.chunks(speech, e.maxChars)) { ok -> finished(mine, ok) }
    }

    @Synchronized
    private fun finished(mine: Int, ok: Boolean) {
        if (mine != session) return
        flow.value = if (ok) ReadAloudState() else ReadAloudState(unavailable = true)
        // A failed engine is not kept: the next read starts a fresh one instead of reusing a dead one forever.
        if (!ok) { engine?.shutdown(); engine = null }
    }

    /** Stops any reading now; safe to call at any time (the app going to the background calls it). */
    @Synchronized
    fun stop() {
        if (flow.value.speakingId == null) return
        session++
        engine?.stop()
        flow.value = ReadAloudState(unavailable = flow.value.unavailable)
    }

    /** Stops the reading only when the message being read is one [matches] claims: a view leaving stops its own, not another's. */
    @Synchronized
    fun stopMatching(matches: (id: String) -> Boolean) {
        if (flow.value.speakingId?.let(matches) == true) stop()
    }

    /** Releases the engine (the app calls this when it leaves the foreground); the next [toggle] starts a new one. */
    @Synchronized
    fun release() {
        stop()
        engine?.shutdown(); engine = null
    }

    /** Clears the "no speech engine" note once the user has seen it. */
    @Synchronized
    fun clearUnavailable() { if (flow.value.unavailable) flow.value = flow.value.copy(unavailable = false) }

    companion object {
        fun forContext(context: Context): ReadAloudController { val app = context.applicationContext; return ReadAloudController { AndroidSpeechEngine(app) } }
    }
}

/** `android.speech.tts.TextToSpeech` as a [SpeechEngine]; initialises asynchronously and speaks what was queued once ready. */
class AndroidSpeechEngine(context: Context) : SpeechEngine {
    private val lock = Any()
    private val audio = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val focusRequest: AudioFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        .setOnAudioFocusChangeListener { change -> if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) focusLost() }
        .build()
    private var ready = false
    private var failed = false
    private var pending: (() -> Unit)? = null
    private var onFinished: ((Boolean) -> Unit)? = null
    private var generation = 0
    private var lastIndex = -1
    private val tts: TextToSpeech = TextToSpeech(context.applicationContext) { status ->
        val run: (() -> Unit)?
        synchronized(lock) {
            if (status == TextToSpeech.SUCCESS) ready = true else failed = true
            run = pending.takeIf { ready }; pending = null
        }
        if (status != TextToSpeech.SUCCESS) finish(null, false) else run?.invoke()
    }

    override val maxChars: Int get() = runCatching { TextToSpeech.getMaxSpeechInputLength() }.getOrDefault(3900).coerceIn(200, 4000) - 100

    init {
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) { parse(utteranceId)?.let { (gen, index) -> if (index == synchronized(lock) { lastIndex }) finish(gen, true) } }
            @Deprecated("Deprecated in Java") override fun onError(utteranceId: String?) { parse(utteranceId)?.let { finish(it.first, false) } }
            override fun onError(utteranceId: String?, errorCode: Int) { parse(utteranceId)?.let { finish(it.first, false) } }
            // onStop is the answer to stop(): the controller already moved on, so nothing to report.
        })
    }

    private fun parse(id: String?): Pair<Int, Int>? {
        val parts = id?.split(':') ?: return null
        if (parts.size != 2) return null
        return (parts[0].toIntOrNull() ?: return null) to (parts[1].toIntOrNull() ?: return null)
    }

    /** Another app took the audio (a call, music): stop reading and end the reading as stopped, not as an error. */
    private fun focusLost() {
        val callback = synchronized(lock) { generation++; pending = null; onFinished.also { onFinished = null } }
        runCatching { tts.stop() }
        callback?.invoke(true)
    }

    private fun abandonFocus() { runCatching { audio?.abandonAudioFocusRequest(focusRequest) } }

    /** Reports to the speak call of [gen] (null: whatever is current) unless it was stopped or replaced. */
    private fun finish(gen: Int?, ok: Boolean) {
        val callback = synchronized(lock) {
            if (gen != null && gen != generation) return
            onFinished.also { onFinished = null }
        }
        abandonFocus()
        callback?.invoke(ok)
    }

    override fun speak(chunks: List<String>, onFinished: (ok: Boolean) -> Unit) {
        val gen: Int
        val run: () -> Unit
        val failedNow: Boolean
        synchronized(lock) {
            gen = ++generation
            this.onFinished = onFinished
            lastIndex = chunks.lastIndex
            failedNow = failed
            run = {
                for ((i, chunk) in chunks.withIndex()) {
                    if (tts.speak(chunk, TextToSpeech.QUEUE_ADD, null, "$gen:$i") != TextToSpeech.SUCCESS) { finish(gen, false); break }
                }
            }
            if (!ready && !failed) pending = run
        }
        // No focus (a call is active, say): do not talk over it; the reading just ends.
        val manager = audio
        val granted = manager == null || runCatching { manager.requestAudioFocus(focusRequest) }.getOrNull() == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (!granted) { finish(gen, true); return }
        if (failedNow) finish(gen, false) else if (synchronized(lock) { ready }) run()
    }

    override fun stop() {
        synchronized(lock) { generation++; onFinished = null; pending = null }
        runCatching { tts.stop() }
        abandonFocus()
    }

    override fun shutdown() {
        stop()
        runCatching { tts.shutdown() }
    }
}
