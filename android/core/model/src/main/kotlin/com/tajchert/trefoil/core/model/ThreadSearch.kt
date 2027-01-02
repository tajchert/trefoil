package com.tajchert.trefoil.core.model

import java.text.Normalizer

/* Message search and Find in Thread, adapted from T3 Code `threadSearch.ts`, `paletteSearch.ts`, `threadFind.ts` and `threadFindStore.ts` (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */

/** Upstream query cap for both searches; longer text is cut before it is sent. */
const val THREAD_SEARCH_QUERY_MAX = 200

enum class MessageSearchSource { User, Assistant }

/** One thread whose messages match (`orchestration.searchThreads`). Older servers omit [quality] and [messageId]. */
data class MessageSearchMatch(
    val threadId: String, val projectId: String, val source: MessageSearchSource, val snippet: String,
    val messageCreatedAt: String? = null, val quality: Double? = null, val messageId: String? = null,
)

/** [threads] are rows of matching older settled threads that a slim shell does not hold. */
data class MessageSearchResult(val matches: List<MessageSearchMatch>, val threads: List<ThreadSummary> = emptyList())

/** Text around the hit to start at, each at most 256 characters. */
data class ThreadFindNear(val before: String, val after: String)
/** The message (or activity) and its hit Find starts from. */
data class ThreadFindStart(val entryId: String, val occurrence: Int = 0, val near: ThreadFindNear? = null)
/** A hit: [entryId] is a message id, or a turn item id for anything else; [occurrence] counts within that entry. */
data class ThreadFindMatch(val entryId: String, val runId: String?, val occurrence: Int)
data class ThreadFindResult(val totalMatches: Int, val activeIndex: Int, val match: ThreadFindMatch?)
/** What Find opens on: a search result's words and place. */
data class PendingThreadFind(val query: String, val start: ThreadFindStart? = null)

enum class ThreadSearchFailure { Offline, Unsupported, Failed }
class ThreadSearchException(val failure: ThreadSearchFailure, message: String) : Exception(message)

/** Whether the server can search messages for [query]: it needs a word of three letters (two for CJK). */
fun isMessageSearchable(query: String): Boolean = messageSearchTokens(query).long.isNotEmpty()

/** Sorted, non-overlapping ranges of [snippet] to emphasise for [query]. */
fun messageSearchRanges(snippet: String, query: String): List<IntRange> = searchTokenRanges(snippet, query)

/** Every hit of [query] in rendered [text], in order, as the server's Find counts them. */
fun threadFindRanges(text: String, query: String): List<IntRange> {
    if (text.isEmpty() || query.isEmpty()) return emptyList()
    val compiled = compiledFind?.takeIf { it.query == query } ?: FindQuery(query).also { compiledFind = it }
    val folded = foldFindCase(text)
    val pattern = compiled.pattern ?: compiled.dotted?.takeIf { '\u0307' in folded }
    val ranges = ArrayList<IntRange>()
    var cursor = 0
    while (cursor <= folded.length) {
        val hit = if (pattern != null) pattern.find(folded, cursor)?.range
            else folded.indexOf(compiled.folded, cursor).takeIf { it >= 0 }?.let { it until it + compiled.folded.length }
        if (hit == null) break
        val end = hit.last + 1
        cursor = when {
            hit.isEmpty() -> end + 1
            !splitsCharacter(folded, end) -> { ranges += hit; end }
            // Resume inside the rejected hit: a valid match can overlap it.
            pattern != null -> hit.first + Character.charCount(folded.codePointAt(hit.first))
            else -> end
        }
    }
    return ranges
}

/**
 * The Find a tapped message result opens, on the snippet's hit: the whole query when the snippet holds it as typed, else
 * its longest word in the snippet, written as the snippet writes it ("Café").
 */
fun findForMessageMatch(match: MessageSearchMatch, query: String): PendingThreadFind {
    val snippet = match.snippet
    // The snippet collapses paragraph breaks, which Find does not search across.
    val together = match.quality == null || match.quality >= MESSAGE_PHRASE_QUALITY
    val tokens = messageSearchTokens(query)
    val long = tokens.long.sortedByDescending { it.length }
    val word = long.firstOrNull { searchTokenRanges(snippet, it).isNotEmpty() } ?: long.firstOrNull() ?: query
    val words = searchTokenRanges(snippet, word, separateTouching = true)
    val exact = if (tokens.exact) searchTokenRanges(snippet, query).firstOrNull() else null
    // The exact phrase is shown with Markdown marks between its words, which the rendered text does not have.
    val formatted = exact != null && tokens.words.size > 1 && findMessagePhrase(snippet.substring(exact), tokens.words.joinToString(" ")) == null
    val shown = (if (formatted) words.firstOrNull { it.first >= exact!!.first && it.last <= exact.last } else null)
        ?: exact
        ?: (if (together) findMessagePhrase(snippet, query) else null)
        // As search ranked it: a whole word ("Café"), then a word start ("Cafeteria"), then "decafe".
        ?: words.firstOrNull { startsWordAt(snippet, it.first) && endsWordAt(snippet, it.last + 1) }
        ?: words.firstOrNull { startsWordAt(snippet, it.first) }
        ?: words.firstOrNull()
        ?: return PendingThreadFind(word, match.messageId?.let { ThreadFindStart(it) })
    // The message can hold the same text earlier, as in "décafé, then café".
    val near = ThreadFindNear(nearTail(snippet.substring(0, shown.first)), nearHead(snippet.substring(shown.last + 1)))
    return PendingThreadFind(snippet.substring(shown), match.messageId?.let { ThreadFindStart(it, near = near) })
}

/** The [NEAR_LENGTH] characters next to the hit, never half of a surrogate pair. */
private fun nearHead(text: String): String = text.take(NEAR_LENGTH).let { if (it.length < text.length && it.last().isHighSurrogate()) it.dropLast(1) else it }
private fun nearTail(text: String): String = text.takeLast(NEAR_LENGTH).let { if (it.length < text.length && it.first().isLowSurrogate()) it.drop(1) else it }

/* Shared pattern pieces. Android's regex engine (ICU) and the JVM's read `\s`, `\w` and case-insensitive matching differently,
 * so whitespace is JavaScript's `\s` written out, and text and pattern are folded beforehand instead of ignoring case. */
private const val WS = "\\u0009-\\u000D\\u0020\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF"
private val WHITESPACE = Regex("[$WS]+")
private const val SPECIAL = ".*+?^\${}()|[]\\"
private fun escapePattern(text: String): String = buildString { text.forEach { if (it in SPECIAL) append('\\'); append(it) } }
/** The characters of [WS]. */
internal fun isWhitespace(char: Char): Boolean = when (char) {
    in '\u0009'..'\u000D', ' ', '\u00A0', '\u1680', in '\u2000'..'\u200A', '\u2028', '\u2029', '\u202F', '\u205F', '\u3000', '\uFEFF' -> true
    else -> false
}
private fun nfc(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFC)

/* Find: `threadSearch.ts` `findThreadSearchOccurrences`. */

/** Folds case and curly quotes in place, so offsets still read from the source: "İ" is the one letter whose lower case is longer. */
private fun foldFindCase(text: String): String = text.replace('İ', 'i').lowercase()
    .replace('ς', 'σ').replace('‘', '\'').replace('’', '\'').replace('“', '"').replace('”', '"')

/** "İ" can also be stored as I and a combining dot, which a plain i finds too. */
private val UNDOTTED_I = Regex("i(?!\\u0307)")
private fun foldedPattern(text: String): String = escapePattern(text).replace(UNDOTTED_I, "i\\\\u0307?")

/** A decomposed match must end on a whole character: ᄒ+ᅡ (하) is also how ᄒ+ᅡ+ᆫ (한) starts. */
private const val WHOLE_CHARACTER_END = "(?![\\p{M}\\u1160-\\u11FF\\uD7B0-\\uD7FF])"

/** A mark continues only into marks, a final jamo into marks or finals, a vowel jamo into vowels or finals too. */
private fun wholeCharacterEndFor(text: String): String {
    val last = text.lastOrNull() ?: return ""
    return when {
        last in '\u1160'..'\u11A7' || last in '\uD7B0'..'\uD7CA' -> WHOLE_CHARACTER_END
        last in '\u11A8'..'\u11FF' || last in '\uD7CB'..'\uD7FF' -> "(?![\\p{M}\\u11A8-\\u11FF\\uD7CB-\\uD7FF])"
        isMark(text.codePointBefore(text.length)) -> "(?!\\p{M})"
        else -> ""
    }
}

/** As in composed text, a match never ends on a letter that the next mark (U+0300 and up) composes with. */
private fun splitsCharacter(text: String, end: Int): Boolean =
    end in 1 until text.length && text[end].code >= 0x300 && nfc(text.substring(end - 1, end + 1)).length == 1

/** A phrase can mix "é" and "e\u0301": each character of [pattern] is spelled both ways on its own. */
private fun matchMixedForms(pattern: String): String = buildString {
    var index = 0
    while (index < pattern.length) {
        val character = String(Character.toChars(pattern.codePointAt(index)))
        index += character.length
        val parts = if (character[0].code < 0x80) emptyList() else Normalizer.normalize(character, Normalizer.Form.NFD).codePoints().toArray().map { String(Character.toChars(it)) }
        if (parts.size < 2) { append(character); continue }
        val end = if (index == pattern.length) WHOLE_CHARACTER_END else ""
        append("(?:").append(character)
        // A prefix may already be composed, as in ê + acute for ế.
        for (split in 1 until parts.size) {
            append('|').append(escapePattern(nfc(parts.take(split).joinToString("")) + parts.drop(split).joinToString(""))).append(end)
        }
        append(')')
    }
}

private class FindQuery(val query: String) {
    val folded: String = foldFindCase(query)
    /** Null when a plain search for [folded] is enough. */
    val pattern: Regex?
    /** Used without a [pattern] when the text holds a combining dot. */
    val dotted: Regex?
    init {
        // Lowercasing İ gives i and a combining dot, which NFC composes again only for a capital I.
        val composed = foldFindCase(nfc(query).replace("i\u0307", "i"))
        val decomposed = foldFindCase(Normalizer.normalize(query, Normalizer.Form.NFD))
        // Decomposed first, so a composed İ matches the full I\u0307 instead of stopping at I.
        val forms = listOf(decomposed, folded, composed).distinct()
        val words = folded.split(WHITESPACE)
        pattern = if (words.size == 1 && forms.size == 1) null else {
            // Whitespace in the query matches any run of whitespace, as search snippets collapse it.
            val alternatives = forms.mapTo(ArrayList()) { form -> form.split(WHITESPACE).joinToString("[$WS]+", transform = ::foldedPattern) }
            if (forms.size > 1) {
                alternatives[forms.indexOf(decomposed)] += WHOLE_CHARACTER_END
                if (forms.size > 2) alternatives[forms.indexOf(folded)] += wholeCharacterEndFor(folded)
                val literal = alternatives[forms.indexOf(composed)]
                matchMixedForms(literal).takeIf { it != literal }?.let { alternatives += it }
            }
            // A leading run starts only where whitespace starts, so a miss scans each run once, not from every offset in it.
            Regex((if (words[0].isEmpty()) "(?<![$WS])" else "") + "(?:${alternatives.joinToString("|")})")
        }
        dotted = if (pattern == null && 'i' in folded) Regex(foldedPattern(folded)) else null
    }
}
/** Callers scan every block with the same active query. */
@Volatile private var compiledFind: FindQuery? = null

/* Message search: the token and highlight rules of `paletteSearch.ts`. Left out here, since they only touch how a snippet is
 * emphasised: hits inside commit hashes, separate kana voicing marks, and Markdown headings (a snippet is one line). */

internal class MessageSearchTokens(val long: List<String>, val words: List<String>, val exact: Boolean)

private const val QUOTES = "\"'`“”‘’"
private const val DOUBLE_QUOTES = "\"“”"
/** Written together as typed: 1 for whole words and 0.25 more. */
private const val MESSAGE_PHRASE_QUALITY = 1.25
/** A token shorter than this must start a word: "fts" is not in "drafts". */
private const val MESSAGE_WORD_START_LENGTH = 4
private const val NEAR_LENGTH = 120
/** Whitespace and Markdown marks between two words of an exact query. */
private const val EXACT_PHRASE_GAP = 16

/** Every `long` token must match; no long token means no search. Accents stay. */
internal fun messageSearchTokens(query: String): MessageSearchTokens {
    val words = nfc(query.trim { isWhitespace(it) || it in QUOTES }.replace('‘', '\'').replace('’', '\'')).lowercase()
        .split(WHITESPACE).filter { it.isNotEmpty() }
    val trimmed = query.trim(::isWhitespace)
    val exact = trimmed.length > 2 && trimmed.first() in DOUBLE_QUOTES && trimmed.last() in DOUBLE_QUOTES
    return MessageSearchTokens(words.filter { word ->
        val length = word.codePointCount(0, word.length)
        length >= 3 || (length == 2 && word.any { isCjk(it.code) || it in '\uAC00'..'\uD7AF' })
    }, words, exact)
}

private fun type(code: Int): Int = Character.getType(code)
private fun isLower(code: Int) = type(code) == Character.LOWERCASE_LETTER.toInt()
private fun isUpper(code: Int) = type(code) == Character.UPPERCASE_LETTER.toInt()
private fun isDigit(code: Int) = type(code).let { it == Character.DECIMAL_DIGIT_NUMBER.toInt() || it == Character.LETTER_NUMBER.toInt() || it == Character.OTHER_NUMBER.toInt() }
private fun isAlphanumeric(code: Int) = Character.isLetter(code) || isDigit(code)
private fun isSymbol(code: Int) = type(code) == Character.OTHER_SYMBOL.toInt()
private fun isMark(code: Int) = type(code).let { it == Character.NON_SPACING_MARK.toInt() || it == Character.COMBINING_SPACING_MARK.toInt() || it == Character.ENCLOSING_MARK.toInt() }
/** A vowel sign or accent; variation selectors follow emoji, not letters. */
private fun isLetterMark(code: Int) = isMark(code) && type(code) != Character.ENCLOSING_MARK.toInt() && code !in 0xFE00..0xFE0F && code !in 0xE0100..0xE01EF
/** Chinese and Japanese text has no spaces, so each ideograph or kana starts a word. */
private fun isCjk(code: Int) = code in 0x3040..0x30FF || code in 0x3400..0x4DBF || code in 0x4E00..0x9FFF || code in 0xF900..0xFAFF
/** Thai, Lao, Myanmar and Khmer: a letter after a mark stays their only word start. */
private fun isSpaceless(code: Int) = code in 0x0E00..0x0EFF || code in 0x1000..0x109F || code in 0x1780..0x17FF
private fun isAccent(code: Int) = code in 0x300..0x36F || code in 0x1AB0..0x1AFF || code in 0x1DC0..0x1DFF || code in 0xFE20..0xFE2F
private fun isAccentAt(text: String, index: Int) = index in text.indices && isAccent(text[index].code)

private const val ACCENT_CLASS = "[\\u0300-\\u036F\\u1AB0-\\u1AFF\\u1DC0-\\u1DFF\\uFE20-\\uFE2F]"
/** The separate accents the server's index drops: any run of them reads as part of the letter before it. */
private const val DROPPED_ACCENTS = "[\\u0300-\\u0304\\u0306-\\u030C\\u030F\\u0311\\u031B\\u0323-\\u0328\\u032D\\u032E\\u0330\\u0331]"
private val DROPPED_ACCENT = Regex(DROPPED_ACCENTS)
private const val AFTER_LETTER = "(?<=[\\p{L}\\p{N}])"
private const val INSIDE = "(?:$AFTER_LETTER$DROPPED_ACCENTS+)?"
private const val BETWEEN = "(?:$AFTER_LETTER$ACCENT_CLASS{1,3})?"

/** Folded units below U+3400, 0 until first used. Threads may race to fill an entry, always with the same value. */
private val foldedUnits = CharArray(0x3400)
private fun foldUnit(char: Char): Char {
    // ASCII only lowercases, which [foldInPlace] does; ideographs and Hangul syllables fold to themselves.
    if (char.code < 0x80 || char in '\u3400'..'\u9FFF' || char in '\uAC00'..'\uD7A3' || char.isSurrogate()) return char
    if (char.code >= foldedUnits.size) return computeFoldedUnit(char)
    val known = foldedUnits[char.code]
    return if (known != '\u0000') known else computeFoldedUnit(char).also { foldedUnits[char.code] = it }
}
internal fun computeFoldedUnit(char: Char): Char {
    val folded = Normalizer.normalize(char.toString(), Normalizer.Form.NFKD).filterNot { isMark(it.code) }.lowercase()
    if (folded.length != 1) return char
    return when (folded[0]) {
        'ς' -> 'σ'; '‘', '’' -> '\''
        // Letters with a stroke or no dot do not decompose.
        'ł' -> 'l'; 'ø' -> 'o'; 'đ', 'ð' -> 'd'; 'ħ' -> 'h'; 'ı' -> 'i'
        else -> folded[0]
    }
}
/** Case and accents folded one UTF-16 unit at a time, so offsets still read from [text]. */
internal fun foldInPlace(text: String): String = String(CharArray(text.length) { foldUnit(text[it]) }).lowercase()
private fun lowerInPlace(text: String): String = text.lowercase().let { if (it.length == text.length) it else foldInPlace(text) }
private fun stripAccents(word: String): String = word.filterNot { it in '\u0300'..'\u036F' }

/** Whether [character] starts a word after [previous] and [beforePrevious] (null at the start). */
private fun isWordStart(beforePrevious: Int?, previous: Int?, character: Int, next: Int?): Boolean {
    if (!isAlphanumeric(character) && !isSymbol(character)) return false
    if (previous == null) return true
    // "Julius’s": a possessive or contraction does not start a word.
    if ((previous == '\''.code || previous == '’'.code) && beforePrevious != null && isAlphanumeric(beforePrevious)) return false
    val continues = isAlphanumeric(previous) || (isLetterMark(previous) && isAlphanumeric(character) && !isSpaceless(character))
    return !continues || (isLower(previous) && isUpper(character)) ||
        // The last capital of an acronym starts the next word: "JSONSchema".
        (isUpper(previous) && isUpper(character) && next != null && isLower(next)) ||
        isDigit(previous) != isDigit(character) || isCjk(character)
}

private fun startsWordAt(text: String, index: Int): Boolean {
    val character = text[index].code
    // A token that opens with punctuation (such as ".ts") brings its own boundary.
    if (!isAlphanumeric(character) && !isSymbol(character)) return true
    // Accents are read as part of their letter, except at the very start.
    fun back(from: Int): Int { var at = from; while (at > 0 && isAccentAt(text, at)) at--; return at }
    val previous = back(index - 1)
    var next = index + 1
    while (isAccentAt(text, next)) next++
    return isWordStart(text.getOrNull(back(previous - 1))?.code, text.getOrNull(previous)?.code, character, text.getOrNull(next)?.code)
}

/** Whether a word ends right before [end]: "cafe" does in "Cafe\u0301" but not in "Cafe\u0301teria". */
private fun endsWordAt(text: String, end: Int): Boolean {
    var start = end
    while (isAccentAt(text, start - 1)) start--
    var after = end
    while (isAccentAt(text, after)) after++
    val next = text.getOrNull(after)?.code ?: return true
    // A vowel sign, or a joiner before a letter, continues the word.
    if (isLetterMark(next) || ((next == 0x200C || next == 0x200D) && text.getOrNull(after + 1)?.let { isAlphanumeric(it.code) } == true)) return false
    if (!isAlphanumeric(next)) return true
    if (start == after) return startsWordAt(text, end)
    return isWordStart(text.getOrNull(start - 2)?.code, text.getOrNull(start - 1)?.code, next, text.getOrNull(after + 1)?.code)
}

/** [word] as a pattern that also reads it with dropped accents on its letters. */
private fun accentedWordPattern(word: String): String =
    word.codePoints().toArray().joinToString(INSIDE) { escapePattern(String(Character.toChars(it))) }

/** Compiled words of the latest queries: every snippet of a result list is searched for the same ones. */
@Volatile private var accentedWords: Map<String, Regex> = emptyMap()
private fun accentedWord(word: String): Regex = accentedWords[word] ?: Regex(accentedWordPattern(word)).also { compiled ->
    accentedWords = (if (accentedWords.size < 32) accentedWords else emptyMap()) + (word to compiled)
}

/** The [words] side by side; an exact query also allows Markdown marks between them. Null for a single word. */
private fun wordsTogether(words: List<String>, exact: Boolean): Regex? {
    // A word that folds to nothing would match anywhere.
    if (words.size < 2 || words.any { it.isEmpty() }) return null
    val escaped = words.map(::accentedWordPattern)
    if (!exact) return Regex("(?<![\\p{L}\\p{N}])${escaped.joinToString("$BETWEEN[$WS]+")}$BETWEEN(?!$ACCENT_CLASS*[\\p{L}\\p{N}])")
    return Regex(buildString {
        append(escaped[0])
        for (index in 1 until words.size) {
            // A word with a mark of its own at the gap allows only whitespace: one way to read each run.
            append(BETWEEN).append(if (words[index - 1].last() in MARKDOWN_MARKS || words[index].first() in MARKDOWN_MARKS) "[$WS]{1,$EXACT_PHRASE_GAP}"
                else "(?![$WS$MARKDOWN_MARKS]{${EXACT_PHRASE_GAP + 1}})[$MARKDOWN_MARKS]*[$WS]+(?!`{3}|~{3})[$MARKDOWN_MARKS]*")
            append(escaped[index])
        }
        append("(?:$AFTER_LETTER$ACCENT_CLASS+)?")
    })
}
private const val MARKDOWN_MARKS = "*_~`"

/** Where [pattern] sits in [text] at or after [from] as whole words; [searched] is [text] folded in place. */
private fun findPhrase(text: String, searched: String, pattern: Regex, from: Int = 0): IntRange? {
    var at = from
    while (at <= searched.length) {
        val hit = pattern.find(searched, at)?.range ?: return null
        if (startsWordAt(text, hit.first) && endsWordAt(text, hit.last + 1)) return hit
        at = hit.first + Character.charCount(searched.codePointAt(hit.first))
    }
    return null
}

/** Where the query's words are written together in [text], ignoring case and accents; null for a single word. */
private fun findMessagePhrase(text: String, query: String): IntRange? {
    val tokens = messageSearchTokens(query)
    fun straight(value: String) = value.replace('‘', '\'').replace('’', '\'')
    return wordsTogether(tokens.words, tokens.exact)?.let { findPhrase(text, straight(lowerInPlace(text)), it) }
        ?: wordsTogether(tokens.words.map { stripAccents(foldInPlace(it)) }, tokens.exact)?.let { findPhrase(text, foldInPlace(text), it) }
}

/** `findSearchTokenRanges`. Find needs "error" in "errorerror" apart ([separateTouching]); highlights join it into one run. */
private fun searchTokenRanges(text: String, query: String, separateTouching: Boolean = false): List<IntRange> {
    val tokens = messageSearchTokens(query)
    val searched = foldInPlace(text)
    val ranges = ArrayList<IntRange>()
    // An exact query lights up only where its words are written together.
    if (tokens.exact && tokens.words.size > 1) {
        val folded = tokens.words.map(::foldInPlace)
        for (words in listOf(folded, folded.map(::stripAccents)).distinct()) {
            val phrase = wordsTogether(words, exact = true) ?: continue
            var found = findPhrase(text, searched, phrase)
            while (found != null) { ranges += found; found = findPhrase(text, searched, phrase, found.last + 1) }
        }
        return separateExactRanges(ranges)
    }
    // Each folded token, and whether it must start a word; a spelling any token allows mid-word lights up mid-word.
    val spellings = LinkedHashMap<String, Boolean>()
    for (token in tokens.long) {
        val short = token.codePointCount(0, token.length) < MESSAGE_WORD_START_LENGTH
        val word = foldInPlace(token)
        // Some tokens fold to nothing ("´´´"), which would match everywhere.
        for (key in listOf(word, stripAccents(word))) if (key.isNotEmpty()) spellings[key] = short && spellings[key] != false
    }
    val decomposed = DROPPED_ACCENT.containsMatchIn(text)
    for ((token, needsWordStart) in spellings) {
        val pattern = if (decomposed) accentedWord(token) else null
        var at = 0
        while (at <= searched.length) {
            val hit = (if (pattern != null) pattern.find(searched, at)?.range else searched.indexOf(token, at).takeIf { it >= 0 }?.let { it until it + token.length }) ?: break
            // Trailing decomposed accents stay inside the highlight.
            var end = hit.last + 1
            if (isAlphanumeric(text[end - 1].code)) while (isAccentAt(text, end)) end++
            val skipped = if (tokens.exact) !startsWordAt(text, hit.first) || !endsWordAt(text, end)
                else needsWordStart && !startsWordAt(text, hit.first)
            if (skipped) at = hit.first + 1 else { ranges += hit.first until end; at = end }
        }
    }
    return if (tokens.exact) separateExactRanges(ranges) else mergeRanges(ranges, separateTouching)
}

private fun mergeRanges(ranges: List<IntRange>, keepTouching: Boolean): List<IntRange> {
    val merged = ArrayList<IntRange>()
    for (range in ranges.sortedBy { it.first }) {
        val last = merged.lastOrNull()
        if (last != null && range.first <= (if (keepTouching) last.last else last.last + 1)) merged[merged.lastIndex] = last.first..maxOf(last.last, range.last)
        else merged += range
    }
    return merged
}

/** Overlaps go, longest first; touching exact matches stay apart, so Find opens on the first one alone. */
private fun separateExactRanges(ranges: List<IntRange>): List<IntRange> {
    val kept = ArrayList<IntRange>()
    for (range in ranges.sortedWith(compareBy<IntRange> { it.first }.thenByDescending { it.last })) if (range.first > (kept.lastOrNull()?.last ?: -1)) kept += range
    return kept
}
