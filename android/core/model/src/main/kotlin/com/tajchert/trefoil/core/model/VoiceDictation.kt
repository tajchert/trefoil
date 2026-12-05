package com.tajchert.trefoil.core.model

/**
 * Voice dictation contract shared by the transcription prompt builder (here) and the app's recorder and
 * Cloudflare Whisper client. Hint inputs, prompts and transcripts are conversation content: never log them.
 */
enum class DictationLanguage(val whisperCode: String?) {
    /** Whisper detects the language per clip; best for mixed Polish and English. */
    Auto(null),
    Polish("pl"),
    English("en"),
}

/** Thread context the prompt builder may draw names from. Every field is optional; lists are newest first. */
data class TranscriptionHintInput(
    val projectTitle: String? = null,
    val threadTitle: String? = null,
    val branch: String? = null,
    /** Recent message texts of the thread (user and assistant), newest first. */
    val recentMessages: List<String> = emptyList(),
    /** Repository-relative paths of files the thread changed or mentioned, newest first. */
    val filePaths: List<String> = emptyList(),
    /** Current composer text before the insertion point; its tail gives Whisper continuity. */
    val draftBeforeCursor: String = "",
)

/**
 * Builds the Whisper `initial_prompt`: a short natural-language sentence naming the identifiers the user is
 * likely to say, followed by the draft tail. Returns null when there is nothing useful to send.
 * Implemented by the hints stream; see BRIEF.md.
 */
fun buildTranscriptionPrompt(input: TranscriptionHintInput, language: DictationLanguage): String? = null

/**
 * Inserts [transcript] into [text], replacing the selection, with spacing and capitalisation fitted to the
 * surroundings. Returns the new text and the cursor position after the insertion. Implemented by the hints stream.
 */
fun insertTranscript(text: String, selectionStart: Int, selectionEnd: Int, transcript: String): Pair<String, Int> {
    val start = selectionStart.coerceIn(0, text.length)
    val end = selectionEnd.coerceIn(start, text.length)
    val inserted = transcript.trim()
    return (text.substring(0, start) + inserted + text.substring(end)) to (start + inserted.length)
}
