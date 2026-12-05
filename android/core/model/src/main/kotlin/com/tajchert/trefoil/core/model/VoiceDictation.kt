package com.tajchert.trefoil.core.model

import kotlin.math.pow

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
 *
 * Whisper drops the first spoken word when the prompt is a bare word list, so the names are phrased as a sentence
 * (`Rozmowa o kodzie projektu X. Nazwy: a, b.`). File names and backticked spans rank first, then identifiers by
 * recency-weighted frequency. The whole prompt stays under [PROMPT_MAX_CHARS] (Whisper's limit is 224 tokens).
 */
fun buildTranscriptionPrompt(input: TranscriptionHintInput, language: DictationLanguage): String? {
    val project = input.projectTitle?.collapseWhitespace()?.trimEnd('.')?.takeIf { it.isNotEmpty() && it.length <= PROJECT_MAX_CHARS }
    val terms = rankedHintTerms(input).filter { it != project }
    val tail = draftTail(input.draftBeforeCursor)
    if (terms.isEmpty() && tail.isEmpty()) return null

    val english = language == DictationLanguage.English
    val intro = when {
        english && project != null -> "A conversation about the code of project $project."
        english -> "A conversation about the code."
        project != null -> "Rozmowa o kodzie projektu $project."
        else -> "Rozmowa o kodzie."
    }
    val namesLabel = if (english) "Names:" else "Nazwy:"
    val budget = PROMPT_MAX_CHARS - (if (tail.isEmpty()) 0 else tail.length + 1)
    val fitted = mutableListOf<String>()
    var length = intro.length + 1 + namesLabel.length + 1 // "Intro. Names: " before the first name
    for (term in terms) {
        if (fitted.size >= MAX_TERMS) break
        val added = term.length + (if (fitted.isEmpty()) 1 else 2) // the closing "." once, then ", " separators
        if (length + added > budget) continue
        fitted += term
        length += added
    }
    val sentence = if (fitted.isEmpty()) intro else "$intro $namesLabel ${fitted.joinToString(", ")}."
    return if (tail.isEmpty()) sentence else "$sentence $tail"
}

/**
 * Inserts [transcript] into [text], replacing the selection, with spacing and capitalisation fitted to the
 * surroundings. Returns the new text and the cursor position after the insertion.
 *
 * A space separates the transcript from a preceding non-whitespace character (except an opening bracket) and from
 * a following letter or digit. The first letter is capitalised at the start of the text or a sentence (after
 * `. ! ?` or a newline) and lower-cased elsewhere, unless the first word looks like an identifier. A single trailing
 * period is dropped when the text after the cursor continues the sentence in lower case. An empty transcript leaves
 * the text, including any selection, untouched.
 */
fun insertTranscript(text: String, selectionStart: Int, selectionEnd: Int, transcript: String): Pair<String, Int> {
    val a = selectionStart.coerceIn(0, text.length)
    val b = selectionEnd.coerceIn(0, text.length)
    val start = minOf(a, b)
    val end = maxOf(a, b)
    var inserted = transcript.trim()
    if (inserted.isEmpty()) return text to end

    val before = text.substring(0, start)
    val after = text.substring(end)
    inserted = fitFirstLetter(inserted, sentenceStart = startsSentence(before))
    val continuesLowercase = after.trimStart(' ', '\t').firstOrNull()?.let { it.isLetter() && it.isLowerCase() } == true
    if (continuesLowercase && inserted.endsWith('.') && !inserted.endsWith("..") && inserted.length > 1) {
        inserted = inserted.dropLast(1)
    }
    val lead = before.lastOrNull()?.let { if (it.isWhitespace() || it in OPENING_BRACKETS) "" else " " } ?: ""
    val trail = if (after.firstOrNull()?.isLetterOrDigit() == true) " " else ""
    val cursor = start + lead.length + inserted.length
    return (before + lead + inserted + trail + after) to cursor
}

private const val PROMPT_MAX_CHARS = 600
private const val MAX_TERMS = 25
private const val MAX_FILE_TERMS = 12
private const val DRAFT_TAIL_CHARS = 150
private const val TERM_MIN_CHARS = 3
private const val TERM_MAX_CHARS = 40
private const val PROJECT_MAX_CHARS = 60
private const val RECENCY_DECAY = 0.9
private val OPENING_BRACKETS = setOf('(', '[', '{')
private val SENTENCE_ENDS = setOf('.', '!', '?')

private val URL = Regex("""(?i)\b(?:https?|ftp|wss?|ssh|file)://\S+|\bwww\.\S+""")
private val EMAIL = Regex("""\S+@\S+\.\S+""")
private val BACKTICKED = Regex("""(?<!`)`([^`\n]+)`(?!`)""")
private val TOKEN = Regex("""[\p{L}\p{N}_.\-]+""")
private val ASCII_NAME = Regex("""[A-Za-z_][A-Za-z0-9_.\-]*""")
private val CALL_SUFFIX = Regex("""\(.*\)$""")

/** Words that match an identifier shape but are prose: abbreviations and common hyphenated words. */
private val COMMON_WORDS = setOf(
    "e.g", "i.e", "m.in", "p.s", "a.m", "p.m", "etc", "itd", "itp", "tzn",
    "follow-up", "built-in", "e-mail", "re-run", "end-to-end", "real-time", "read-only", "up-to-date", "so-called",
    "well-known", "open-source", "step-by-step", "one-off", "opt-in", "opt-out", "sign-in", "log-in", "pre-existing",
    "third-party", "high-level", "low-level", "long-term", "short-term", "full-screen", "side-by-side",
    "day-to-day", "co-authored-by", "non-null", "check-in", "set-up", "drop-down", "add-on", "plug-in",
)

private val SKIPPED_BRANCHES = setOf("main", "master", "head")

/** Hint terms in rank order: file names, backticked spans, branch, then message identifiers. Deduped. */
private fun rankedHintTerms(input: TranscriptionHintInput): List<String> {
    val ranked = LinkedHashSet<String>()
    fileTerms(input.filePaths).take(MAX_FILE_TERMS).forEach(ranked::add)

    val backticked = TermScores()
    val identifiers = TermScores()
    val sources = buildList {
        input.threadTitle?.let { add(it to 1.0) }
        input.recentMessages.forEachIndexed { index, message -> add(message to RECENCY_DECAY.pow(index)) }
    }
    for ((raw, weight) in sources) {
        val text = raw.replace(URL, " ").replace(EMAIL, " ")
        BACKTICKED.findAll(text).forEach { match -> backtickTerm(match.groupValues[1])?.let { backticked.add(it, weight) } }
        TOKEN.findAll(text).forEach { match -> identifierTerm(match.value)?.let { identifiers.add(it, weight) } }
    }
    backticked.ranked().forEach(ranked::add)
    input.branch?.trim()?.takeIf {
        it.isNotEmpty() && it.length <= TERM_MAX_CHARS && it.lowercase() !in SKIPPED_BRANCHES && it.none(Char::isWhitespace)
    }?.let(ranked::add)
    identifiers.ranked().forEach(ranked::add)
    return ranked.toList()
}

/** Basenames of [paths], newest first, each followed by its extension-less name when that is CamelCase. */
private fun fileTerms(paths: List<String>): List<String> = buildList {
    for (path in paths) {
        val base = path.trim().substringAfterLast('/').substringAfterLast('\\')
        if (base.length !in TERM_MIN_CHARS..TERM_MAX_CHARS || base.any(Char::isWhitespace)) continue
        add(base)
        val stem = base.substringBeforeLast('.', missingDelimiterValue = "")
        if (stem.length >= TERM_MIN_CHARS && stem.first().isUpperCase() && isCamel(stem)) add(stem)
    }
}.distinct()

/** A single-name backticked span, without call arguments and directories; null for code or prose. */
private fun backtickTerm(span: String): String? {
    val name = span.trim().replace(CALL_SUFFIX, "").substringAfterLast('/').trim('.', '-')
    if (name.length !in TERM_MIN_CHARS..TERM_MAX_CHARS || !ASCII_NAME.matches(name)) return null
    if (name.lowercase() in COMMON_WORDS || name.none(Char::isLetter)) return null
    return name
}

/** [token] when it is shaped like a code name: CamelCase, camelCase, snake_case, kebab-case or dotted. */
private fun identifierTerm(token: String): String? {
    val name = token.trim('.', '-')
    if (name.length !in TERM_MIN_CHARS..TERM_MAX_CHARS || !ASCII_NAME.matches(name)) return null
    if (name.lowercase() in COMMON_WORDS) return null
    val shaped = isCamel(name) ||
        ('_' in name && name.any(Char::isLetter)) ||
        isKebab(name) ||
        isDotted(name)
    return name.takeIf { shaped }
}

private fun isCamel(name: String): Boolean =
    name.any(Char::isLowerCase) && name.drop(1).any(Char::isUpperCase)

private fun isKebab(name: String): Boolean {
    if ('-' !in name || '.' in name) return false
    val parts = name.split('-')
    return parts.none(String::isEmpty) && parts.count { part -> part.any(Char::isLetter) } >= 2
}

private fun isDotted(name: String): Boolean {
    if ('.' !in name) return false
    val parts = name.split('.')
    return parts.none(String::isEmpty) && parts.all { it.first().isLetter() || it.first() == '_' }
}

/** Recency-weighted occurrence counts, ranked by score then first appearance. */
private class TermScores {
    private val scores = LinkedHashMap<String, Double>()
    fun add(term: String, weight: Double) { scores[term] = (scores[term] ?: 0.0) + weight }
    fun ranked(): List<String> {
        val order = scores.keys.withIndex().associate { (index, term) -> term to index }
        return scores.keys.sortedWith(compareByDescending<String> { scores.getValue(it) }.thenBy { order.getValue(it) })
    }
}

/** The last [DRAFT_TAIL_CHARS] characters of [draft], whitespace collapsed, starting at a whole word. */
private fun draftTail(draft: String): String {
    val text = draft.collapseWhitespace()
    if (text.length <= DRAFT_TAIL_CHARS) return text
    val cut = text.length - DRAFT_TAIL_CHARS
    val tail = text.substring(cut)
    return if (text[cut - 1] == ' ') tail.trim() else tail.substringAfter(' ', missingDelimiterValue = "").trim()
}

private fun String.collapseWhitespace(): String = trim().replace(Regex("""\s+"""), " ")

/** True at the start of the text or a sentence: only spaces or tabs back to the start, a newline, or `. ! ?`. */
private fun startsSentence(before: String): Boolean {
    val last = before.trimEnd(' ', '\t').lastOrNull() ?: return true
    return last == '\n' || last == '\r' || last in SENTENCE_ENDS
}

private fun fitFirstLetter(transcript: String, sentenceStart: Boolean): String {
    val first = transcript.first()
    if (!first.isLetter()) return transcript
    val word = transcript.takeWhile { !it.isWhitespace() }.trimEnd('.', ',', '!', '?', ';', ':')
    if (looksLikeIdentifier(word)) return transcript
    return if (sentenceStart) {
        first.titlecase() + transcript.substring(1)
    } else {
        if (word == "I" || word.startsWith("I'") || word.startsWith("I’")) transcript else first.lowercase() + transcript.substring(1)
    }
}

private fun looksLikeIdentifier(word: String): Boolean =
    word.drop(1).any(Char::isUpperCase) || word.any(Char::isDigit) || '_' in word || '.' in word
