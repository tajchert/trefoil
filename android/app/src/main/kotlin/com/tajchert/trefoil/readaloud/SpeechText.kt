package com.tajchert.trefoil.readaloud

/**
 * Turns an assistant message's markdown into plain text a speech engine can read, and splits it into chunks the engine accepts.
 * Independent of the on-screen markdown parser on purpose: speech needs a different cut (code is skipped, links read as their
 * label, URLs never spelled out). Pure and allocation-light; the text never leaves the device.
 */
object SpeechText {
    /** Spoken once in place of a fenced code block; code read aloud is noise. */
    const val CODE_BLOCK_NOTICE = "Code block omitted."

    private val fence = Regex("^\\s{0,3}(`{3,}|~{3,})")
    private val heading = Regex("^\\s{0,3}#{1,6}\\s+(.*?)\\s*#*\\s*$")
    private val listMarker = Regex("^\\s*(?:[-*+]|\\d{1,9}[.)])\\s+(?:\\[[ xX]]\\s+)?")
    private val quote = Regex("^\\s*(?:>\\s?)+")
    private val rule = Regex("^\\s{0,3}([-*_])(\\s*\\1){2,}\\s*$")
    private val tableSeparator = Regex("^\\s*\\|?\\s*:?-{1,}:?\\s*(\\|\\s*:?-{1,}:?\\s*)*\\|?\\s*$")
    private val image = Regex("!\\[([^\\]]*)]\\([^)]*\\)")
    private val link = Regex("\\[([^\\]]+)]\\([^)]*\\)")
    private val refLink = Regex("\\[([^\\]]+)]\\[[^\\]]*]")
    private val autolink = Regex("<(https?://[^>\\s]+)>")
    private val bareUrl = Regex("https?://[^\\s)>\\]]+")
    private val htmlTag = Regex("</?[A-Za-z][^>]*>")
    private val inlineCode = Regex("`+([^`]+)`+")
    private val bold = Regex("(\\*\\*|__)(?=\\S)(.+?)(?<=\\S)\\1")
    private val italicStar = Regex("\\*(?=\\S)([^*]+?)(?<=\\S)\\*")
    private val italicUnderscore = Regex("(?<![\\p{L}\\p{N}_])_(?=\\S)([^_]+?)(?<=\\S)_(?![\\p{L}\\p{N}_])")
    private val strike = Regex("~~(?=\\S)(.+?)(?<=\\S)~~")
    private val spaces = Regex("[ \\t]+")
    private val sentenceEnd = Regex("(?<=[.!?…])\\s+")

    /** Plain speakable text; paragraphs are separated by a blank line. Empty when nothing speakable remains. */
    fun toSpeech(markdown: String): String {
        val paragraphs = ArrayList<String>()
        val current = ArrayList<String>()
        fun flush() { if (current.isNotEmpty()) { paragraphs += current.joinToString(" "); current.clear() } }
        var fenceMarker: String? = null
        for (raw in markdown.lineSequence()) {
            val open = fenceMarker
            if (open != null) {
                // The block ends at a fence of the same kind that is at least as long.
                val close = fence.find(raw)?.groupValues?.get(1)
                if (close != null && close[0] == open[0] && close.length >= open.length && raw.trim().length == close.length) fenceMarker = null
                continue
            }
            val opening = fence.find(raw)?.groupValues?.get(1)
            if (opening != null) { flush(); paragraphs += CODE_BLOCK_NOTICE; fenceMarker = opening; continue }
            if (raw.isBlank()) { flush(); continue }
            if (rule.matches(raw) || tableSeparator.matches(raw) && raw.contains('-') && raw.contains('|')) { flush(); continue }
            var line = raw
            val head = heading.find(line)
            var closeSentence = false
            if (head != null) { line = head.groupValues[1]; closeSentence = true }
            else {
                line = line.replace(quote, "")
                if (listMarker.containsMatchIn(line)) { line = line.replace(listMarker, ""); closeSentence = true }
                if (line.trimStart().startsWith("|")) { line = tableRow(line); closeSentence = true }
            }
            line = inline(line).trim()
            if (line.isEmpty()) continue
            if (closeSentence) { flush(); line = endSentence(line) }
            current += line
            if (closeSentence) flush()
        }
        flush()
        return paragraphs.joinToString("\n\n") { it.replace(spaces, " ").trim() }.trim()
    }

    private fun tableRow(line: String): String = line.trim().trim('|').split('|').map { it.trim() }.filter { it.isNotEmpty() }.joinToString(", ")

    private fun inline(text: String): String {
        var s = text
        s = image.replace(s) { it.groupValues[1] }
        s = link.replace(s) { it.groupValues[1] }
        s = refLink.replace(s) { it.groupValues[1] }
        s = autolink.replace(s, "link")
        s = bareUrl.replace(s, "link")
        s = htmlTag.replace(s, "")
        s = inlineCode.replace(s) { it.groupValues[1] }
        s = bold.replace(s) { it.groupValues[2] }
        s = italicStar.replace(s) { it.groupValues[1] }
        s = italicUnderscore.replace(s) { it.groupValues[1] }
        s = strike.replace(s) { it.groupValues[1] }
        return s.replace("\\", "")
    }

    private fun endSentence(line: String): String = if (line.last() in ".!?…:;,") line else "$line."

    /**
     * Splits [speech] into pieces of at most [maxChars] (the engine's `getMaxSpeechInputLength`), at paragraph, then sentence, then
     * word boundaries, so a long answer is spoken as a queue instead of being refused whole.
     */
    fun chunks(speech: String, maxChars: Int): List<String> {
        val limit = maxChars.coerceAtLeast(40)
        val out = ArrayList<String>()
        val buffer = StringBuilder()
        fun flush() { if (buffer.isNotBlank()) out += buffer.toString().trim(); buffer.setLength(0) }
        fun add(piece: String) {
            if (buffer.isNotEmpty() && buffer.length + 1 + piece.length > limit) flush()
            if (buffer.isNotEmpty()) buffer.append(' ')
            buffer.append(piece)
        }
        for (paragraph in speech.split("\n\n")) {
            val trimmed = paragraph.trim()
            if (trimmed.isEmpty()) continue
            for (sentence in trimmed.split(sentenceEnd)) {
                if (sentence.length <= limit) { add(sentence); continue }
                flush()
                var rest = sentence.trim()
                while (rest.length > limit) {
                    val cut = rest.lastIndexOf(' ', limit).takeIf { it > limit / 2 } ?: limit
                    out += rest.substring(0, cut).trim()
                    rest = rest.substring(cut).trim()
                }
                if (rest.isNotEmpty()) add(rest)
            }
            // A paragraph break is a longer pause: end the chunk there when it is already sizeable.
            if (buffer.length > limit / 2) flush()
        }
        flush()
        return out.filter { it.isNotBlank() }
    }
}
