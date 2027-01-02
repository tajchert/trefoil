package com.tajchert.trefoil.core.model

import org.junit.Assert.*
import org.junit.Test

class CommandOutputTest {
    private fun shown(vararg chunks: String): String {
        val tail = CommandOutputTail()
        return chunks.map { tail.apply(CommandOutputFrame(replace = false, text = it)) }.last().text
    }

    @Test fun replaceStartsOverAndAppendExtends() {
        val tail = CommandOutputTail()
        tail.apply(CommandOutputFrame(replace = false, text = "old", truncated = true))
        assertEquals(CommandOutput("one\n"), tail.apply(CommandOutputFrame(replace = true, text = "one\n")))
        assertEquals(CommandOutput("one\ntwo"), tail.apply(CommandOutputFrame(replace = false, text = "two")))
        assertEquals(CommandOutput("one\ntwo", running = false, outputTruncated = true, savedOutputPath = "/tmp/log"),
            tail.apply(CommandOutputFrame(replace = false, text = "", running = false, outputTruncated = true, savedOutputPath = "/tmp/log")))
    }

    @Test fun redrawsKeepTheLastStateAlsoAcrossFrames() {
        assertEquals("100%\ndone", shown("10%\r50%\r100%\ndone"))
        assertEquals("50%", shown("10%", "\r", "50%"))
        assertEquals("ok", shown("loading", "\r\u001b", "[K", "ok"))
        assertEquals("ab!", shown("abc", "\b", "!"))
        assertEquals("a\nb\n", shown("a\r", "\nb\r\n"))
        assertEquals("a  b", shown("a\u001b[2C", "b"))
        assertEquals("aXc", shown("abc\u001b[2D", "X"))
        assertEquals("new", shown("old text\u001b[2K\u001b[1G", "new"))
        assertEquals("settled\nnow", shown("settled\nthen", "\rnow\u001b[J"))
    }

    @Test fun zeroPaddedEraseParametersAreReadAsNumbers() {
        assertEquals("     34 passed", shown("FAIL 34 passed\u001b[4G\u001b[01K"))
        assertEquals("ab", shown("abcd\u001b[3G\u001b[00K"))
    }

    @Test fun tabbedRedrawsAreTheSameHoweverTheOutputIsSplit() {
        val cases = listOf(
            "lint:   FAIL\r\tPASS\tok" to "lint:   PASS    ok",
            "one\tfield\r\ntwo\tfield\r\r\n" to "one\tfield\ntwo\tfield\n",
        )
        for ((input, expected) in cases) {
            assertEquals(expected, shown(input))
            assertEquals(expected, shown(*input.map { it.toString() }.toTypedArray()))
            for (cut in 1 until input.length) assertEquals("cut at $cut", expected, shown(input.take(cut), input.drop(cut)))
        }
    }

    @Test fun oldServersScrollPaddingIsRemovedOnlyFromARunningReplacement() {
        val padding = "\n".repeat(63)
        val frame = CommandOutputFrame(replace = true, text = "before\n$padding\u001b[2Jafter")
        assertEquals("before\nafter", CommandOutputTail().apply(frame).text)
        for (other in listOf(frame.copy(replace = false), frame.copy(running = false))) {
            assertEquals("before\n${padding}after", CommandOutputTail().apply(other).text)
        }
    }

    @Test fun otherEscapesAreDroppedAlsoAcrossFrames() {
        assertEquals("red plain", shown("\u001b[3", "1mred\u001b[0m pl", "ain"))
        assertEquals("title", shown("\u001b]0;window na", "me\u0007title"))
        assertEquals("link", shown("\u001b]8;;https://example.test\u001b", "\\link\u001b]8;;\u001b\\"))
        assertEquals("ab", shown("a\u001b[2;5Hb\u0000"))
        // An escape that never ends cannot hide the next line.
        assertEquals("\nvisible", shown("\u001b]0;never ends\nvisible"))
        assertEquals("", shown("\u001b"))
    }

    @Test fun astralCharactersAreOneColumn() {
        assertEquals("X\uD83D\uDE00", shown("\uD83D\uDE00\uD83D\uDE00\rX"))
    }

    @Test fun keptTailIsBoundedAndStartsOnAFreshLine() {
        val tail = CommandOutputTail(maxChars = 100)
        repeat(50) { tail.apply(CommandOutputFrame(replace = false, text = "line $it\n")) }
        val shown = tail.apply(CommandOutputFrame(replace = false, text = "end"))
        assertTrue(shown.text.length <= 100)
        assertTrue(shown.text.startsWith("line "))
        assertTrue(shown.text.endsWith("line 49\nend"))
        assertTrue(shown.tailCut)
        // One endless line is cut too, and never in the middle of a character.
        val wide = CommandOutputTail(maxChars = 5).apply(CommandOutputFrame(replace = true, text = "\uD83D\uDE00".repeat(10)))
        assertEquals("\uD83D\uDE00".repeat(2), wide.text)
    }

    @Test fun serverTruncationIsRemembered() {
        val tail = CommandOutputTail()
        assertTrue(tail.apply(CommandOutputFrame(replace = true, text = "a", truncated = true)).tailCut)
        assertTrue(tail.apply(CommandOutputFrame(replace = false, text = "b")).tailCut)
        assertFalse(tail.apply(CommandOutputFrame(replace = true, text = "c")).tailCut)
    }
}
