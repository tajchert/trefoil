/* Cases ported from T3 Code's codexQuestionBlocks.test (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.ui

import com.tajchert.trefoil.readaloud.SpeechText
import org.junit.Assert.assertEquals
import org.junit.Test

class CodexQuestionBlocksTest {
    private val opener = ":::question_for_user{recommend=1}"
    private val question = "### How often?\n\n1. **Weekly**\n   _Every Friday._\n\n2. **Monthly**"
    private val blank = " ".repeat(opener.length)

    @Test fun blanksTheMarkerLinesAndKeepsEveryOffset() {
        listOf(
            "$opener\n\n$question\n\n:::" to "$blank\n\n$question\n\n   ",
            "I recommend weekly.\n$opener\r\n$question\n:::\n\n" to "I recommend weekly.\n$blank \n$question\n   \n\n",
            ":::question_for_user\n$question\n:::" to "${" ".repeat(20)}\n$question\n   ",
            "```ts\nrun();\n```\n$opener\n$question\n:::" to "```ts\nrun();\n```\n$blank\n$question\n   ",
        ).forEach { (markdown, shown) ->
            assertEquals(shown, blankCodexQuestionFences(markdown))
            assertEquals(markdown.length, shown.length)
        }
    }

    @Test fun leavesAnythingElseAsWritten() {
        listOf(
            "$opener\n\n$question", "$opener\n\n$question\n\n:::\n\nLet me know.", "$question\n\n:::",
            "Write $opener\n\n$question\n\n:::", "$opener now\n\n$question\n\n:::", ":::question_for_users\n\n$question\n\n:::",
            "$opener\n\n$question\n\n:::note\n\nMore.\n\n:::", "```md\n$opener\n\n$question\n\n:::", "$opener\n\n$question\n\n::::",
            ":::", "",
        ).forEach { assertEquals(it, blankCodexQuestionFences(it)) }
    }

    @Test fun speechAndCitationsCarryOnlyTheQuestion() {
        val shown = blankCodexQuestionFences("$opener\n\nHow often?\n\n:::")
        assertEquals("How often?", SpeechText.toSpeech(shown))
        assertEquals("How often?", renderedAssistantText(shown))
        assertEquals("Weekly.\n\nHow often?", renderedAssistantText(blankCodexQuestionFences("Weekly.\n$opener\nHow often?\n:::")))
    }
}
