package com.tajchert.trefoil.core.model

import java.text.Normalizer
import org.junit.Assert.*
import org.junit.Test

/** Cases ported from T3 Code `threadSearch.test.ts`, `paletteSearch.test.ts` and `threadFindStore.test.ts` (MIT). */
class ThreadSearchTest {
    private fun nfd(text: String) = Normalizer.normalize(text, Normalizer.Form.NFD)
    private fun offsets(text: String, query: String) = threadFindRanges(text, query).map { it.first }
    private fun lengths(text: String, query: String) = threadFindRanges(text, query).map { it.last - it.first + 1 }
    private fun spans(text: String, query: String) = messageSearchRanges(text, query).map { it.first to it.last + 1 }
    private fun match(snippet: String, quality: Double? = null, messageId: String? = null) =
        MessageSearchMatch("t", "p", MessageSearchSource.User, snippet, quality = quality, messageId = messageId)
    private fun find(snippet: String, query: String, quality: Double? = null) = findForMessageMatch(match(snippet, quality), query).query

    @Test fun findsNonOverlappingHitsWithSourceOffsets() {
        assertEquals(listOf(0, 11), offsets("Deploy the Deployment", "deploy"))
        assertEquals(listOf(0, 2), offsets("aaaa", "aa"))
        assertEquals(listOf(4), offsets("İİİ needle", "needle"))
        assertEquals(listOf(6), offsets("Visit İstanbul", "istanbul"))
        assertEquals(listOf(4), offsets("Add \"use client\" at the top", "“use client”"))
        assertEquals(listOf(4), offsets("Add “use client” at the top", "\"use client\""))
        assertEquals(listOf(6), offsets("Sure, I’ll check", "i'll"))
        assertEquals(listOf(5), offsets("call fn(x) and fn+x", "fn("))
        assertEquals(listOf(0..5), threadFindRanges("Deploy", "deploy"))
        assertEquals(emptyList<IntRange>(), threadFindRanges("text", ""))
        assertEquals(emptyList<IntRange>(), threadFindRanges("", "text"))
        // Every character a pattern could read as syntax.
        val syntax = "a.b*c+d?e^f\${g}(h)|[i]\\j"
        assertEquals(listOf(2), offsets("x $syntax", syntax))
        assertEquals(listOf(2), offsets("x $syntax  é", "$syntax é"))
    }

    @Test fun findsComposedAndDecomposedLetters() {
        val cafe = "Le cafe\u0301 et le café"
        assertEquals(listOf(3, 15), offsets(cafe, "café"))
        assertEquals(listOf(5, 4), lengths(cafe, "café"))
        assertEquals(listOf(0), offsets("(café) café", "(café)"))
        assertEquals(listOf(4), offsets(nfd("한 하 ế ê"), "하"))
        assertEquals(listOf(11), offsets(nfd("한 하 ế ê"), "ê"))
        assertEquals(listOf(6, 23), offsets(nfd("café cafe cafétéria cafeteria"), "cafe"))
        assertEquals(emptyList<Int>(), offsets(nfd("le café"), "le cafe"))
        assertEquals(listOf(2), offsets("x é e\u0301 ê\u0301", "é é ế"))
        assertEquals(listOf(7), lengths("x é e\u0301 ê\u0301", "é é ế"))
        // A rejected hit must not swallow a valid match that overlaps it.
        assertEquals(listOf(1), offsets("ée\u0301e", "ée"))
        val marked = "กิน नमस्ते ❤\uFE0F"
        assertEquals(listOf(listOf(0), listOf(4), listOf(11)), listOf("ก", "नमस", "❤").map { offsets(marked, it) })
    }

    @Test fun findsBothSpellingsOfADottedI() {
        assertEquals(listOf(0, 3), offsets("I\u0307 İ", "İ"))
        assertEquals(listOf(2, 1), lengths("I\u0307 İ", "İ"))
        assertEquals(listOf(0, 10), offsets("I\u0307stanbul İstanbul", "istanbul"))
        assertEquals(listOf(9, 8), lengths("I\u0307stanbul İstanbul", "istanbul"))
        assertEquals(listOf(0), offsets("I\u0307zmir şehri", "izmir şehri"))
        assertEquals(listOf(0, 4), offsets("I\u0307z iz", "iz"))
        // Lowercasing "İ" gives i and a combining dot: that spelling finds both forms too.
        assertEquals(listOf(0, 10), offsets("I\u0307stanbul İstanbul", "İstanbul".lowercase(java.util.Locale.ROOT)))
        assertEquals(listOf(9, 8), lengths("I\u0307stanbul İstanbul", "İstanbul".lowercase(java.util.Locale.ROOT)))
    }

    @Test(timeout = 5_000) fun whitespaceMatchesAnyRunInLinearTime() {
        assertEquals(listOf(1), offsets("a  z", " z"))
        assertEquals(emptyList<Int>(), offsets(" ".repeat(100_000) + "x", " z"))
        assertEquals(listOf(3, 18), offsets("xx use client and use  client", "use client"))
        assertEquals(listOf(0), offsets("use\u00A0\nclient", "use client"))
        assertEquals(listOf(4), offsets("use client", "client"))
        assertEquals(emptyList<Int>(), offsets("use server", "use client"))
    }

    @Test fun messageSearchNeedsALongWord() {
        listOf("fix", "ci fix", "部署", "하나", "\"fix\"", "don’t").forEach { assertTrue(it, isMessageSearchable(it)) }
        listOf("", "  ", "ci", "a b c", "\"ci\"", "部", "'' ''").forEach { assertFalse(it, isMessageSearchable(it)) }
    }

    @Test fun emphasisesFoldedWordsInTheSourceText() {
        assertEquals(listOf(3 to 7, 8 to 14), spans("Le Café résumé ci", "CAFE resume ci"))
        assertEquals(listOf(0 to 8), spans("שלוםעולם", "שלום עולם"))
        assertEquals(listOf(3 to 8), spans("Le Cafe\u0301 ouvert", "cafe"))
        assertEquals(listOf(5 to 10), spans("Cafe\u0301Tools", "tools"))
        assertEquals(listOf(4 to 12), spans("The re\u0301sume\u0301s", "resume"))
        assertEquals(listOf(0 to 4), spans("Łódź", "lodz"))
        assertEquals(emptyList<Pair<Int, Int>>(), spans("anything", "ci"))
    }

    @Test fun aShortWordMustStartAWord() {
        assertEquals(emptyList<Pair<Int, Int>>(), spans("saved two drafts", "fts"))
        assertEquals(listOf(6 to 9), spans("enableFTS", "fts"))
        assertEquals(listOf(4 to 8), spans("We trust the build", "rust"))
        assertEquals(listOf(0 to 8), spans("gannet’s", "gannet's"))
        assertEquals(listOf(5 to 8), spans("index.ts", ".ts"))
    }

    @Test fun anExactQueryNeedsItsWordsTogether() {
        assertEquals(listOf(4 to 24), spans("the missing osprey files", "\"missing osprey files\""))
        assertEquals(emptyList<Pair<Int, Int>>(), spans("missing the osprey files", "“missing osprey files”"))
        assertEquals(emptyList<Pair<Int, Int>>(), spans("missing${" ".repeat(17)}osprey files", "\"missing osprey files\""))
        assertEquals(listOf(5 to 23), spans("Then run **`vp`** _test_ first", "\"run vp test\""))
        assertEquals(emptyList<Pair<Int, Int>>(), spans("run${"*".repeat(8)} ${"*".repeat(8)}test", "\"run test\""))
        assertEquals(listOf(0 to 13), spans("call **kwargs", "\"call **kwargs\""))
        assertEquals(listOf(5 to 13), spans("quickFix JSONSchema", "\"fix JSON\""))
        assertEquals(listOf(19 to 28), spans("🚀 launching, then 🚀 launch", "\"🚀 launch\""))
        assertEquals(listOf(8 to 12), spans("changed file", "\"file\""))
        assertEquals(emptyList<Pair<Int, Int>>(), spans("changed files", "\"file\""))
        assertEquals(emptyList<Pair<Int, Int>>(), spans("Open किताबें", "\"open किताब\""))
        assertEquals(listOf(0 to 5, 6 to 11), spans("a b c a b c", "\"a b c\""))
    }

    @Test fun aResultOpensOnThePhraseTheSnippetShows() {
        assertEquals("Le Cafe\u0301", find("Le Cafe\u0301 ouvert", "le cafe"))
        assertEquals(emptyList<IntRange>(), threadFindRanges("le cafeteria", "Le Cafe\u0301"))
        assertEquals("deploy Café", find("First deploy the test build. Then deploy Café after approval.", "deploy cafe"))
        // The snippet joins paragraphs that Find searches apart, so it opens on a word instead.
        assertEquals("alpha", find("The alpha bravo update", "alpha bravo", 1.1))
        assertEquals("alpha bravo", find("The alpha bravo update", "alpha bravo", 1.25))
        assertEquals("don’t know", find("I don’t know why", "don't know"))
    }

    @Test fun aResultOpensOnAWholeWordThenAWordStart() {
        for (before in listOf("auto", "e\u0301")) assertEquals("Résumé", find("${before}resume, then Résumé", "resume"))
        assertEquals("résumé", find("Check autoresume before résumés", "resume"))
        assertEquals("fix", find("Please fix the sidebar…", "fix configuracion"))
        assertEquals("sidebar", find("Please fix the sidebar…", "fix sidebar"))
        // Nothing of the query in the snippet: its longest word.
        assertEquals("configuracion", find("Unrelated", "fix configuracion"))
    }

    @Test fun aResultOpensOnAWordOfAFormattedExactPhrase() {
        val found = findForMessageMatch(match("A test: run _vp_ test first", messageId = "m"), "\"run vp test\"")
        assertEquals("test", found.query)
        assertEquals("A test: run _vp_ ", found.start?.near?.before)
        assertEquals("call **kwargs", find("Then call **kwargs", "\"call **kwargs\""))
    }

    @Test fun touchingHitsStayApart() {
        for ((snippet, query) in listOf("errorerror, then error." to "error", "waiting...... done..." to "...")) {
            assertEquals(query, find(snippet, query, 1.0))
            assertEquals(3, threadFindRanges(snippet, query).size)
        }
    }

    @Test fun aResultStartsAtTheSnippetsHit() {
        assertEquals(
            PendingThreadFind("café", ThreadFindStart("message-1", 0, ThreadFindNear("…offer décafé, then ", " with dessert."))),
            findForMessageMatch(match("…offer décafé, then café with dessert.", messageId = "message-1"), "cafe"),
        )
        assertEquals(ThreadFindStart("m"), findForMessageMatch(match("Unrelated", messageId = "m"), "needle").start)
        assertNull("Older servers name no message", findForMessageMatch(match("a needle"), "needle").start)
        val long = findForMessageMatch(match("x".repeat(150) + " needle " + "y".repeat(150), messageId = "m"), "needle").start!!.near!!
        assertEquals(120 to 120, long.before.length to long.after.length)
        // The cut falls inside a rocket on both sides.
        val rockets = findForMessageMatch(match("🚀".repeat(80) + " needle " + "🚀".repeat(80), messageId = "m"), "needle").start!!.near!!
        assertEquals(ThreadFindNear("🚀".repeat(59) + " ", " " + "🚀".repeat(59)), rockets)
    }

    @Test fun characterFastPathsAgreeWithTheFullRules() {
        val whitespace = Regex("[\\u0009-\\u000D\\u0020\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF]")
        for (code in 0..0xFFFF) {
            val char = code.toChar()
            assertEquals("U+%04X".format(code), whitespace.matches(char.toString()), isWhitespace(char))
            if (code < 0x80 || char.isSurrogate()) continue
            val expected = computeFoldedUnit(char).toString().lowercase()
            // Twice: computed, then remembered.
            repeat(2) { assertEquals("U+%04X".format(code), expected, foldInPlace(char.toString())) }
        }
    }
}
