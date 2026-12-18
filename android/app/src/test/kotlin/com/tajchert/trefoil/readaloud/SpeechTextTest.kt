package com.tajchert.trefoil.readaloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechTextTest {
    private fun speech(md: String) = SpeechText.toSpeech(md)

    @Test fun plainParagraphsStayParagraphs() {
        assertEquals("One line.\n\nTwo lines wrap into one.", speech("One line.\n\nTwo lines\nwrap into one."))
    }

    @Test fun fencedCodeIsReplacedByOneNotice() {
        val md = "Run this:\n\n```kotlin\nval x = 1\nprintln(x)\n```\n\nThen done."
        assertEquals("Run this:\n\n${SpeechText.CODE_BLOCK_NOTICE}\n\nThen done.", speech(md))
    }

    @Test fun longerFenceIsNotClosedByAShorterOne() {
        val md = "````\n```\ninner\n```\n````\nafter"
        assertEquals("${SpeechText.CODE_BLOCK_NOTICE}\n\nafter", speech(md))
    }

    @Test fun unclosedFenceSwallowsTheRest() {
        assertEquals("Before\n\n${SpeechText.CODE_BLOCK_NOTICE}", speech("Before\n\n```\ncode forever\nmore code"))
    }

    @Test fun inlineCodeKeepsItsWordsButLosesTheTicks() {
        assertEquals("Call getUser and then save.", speech("Call `getUser` and then ``save``."))
    }

    @Test fun linksReadAsLabelAndUrlsAreNeverSpelled() {
        assertEquals("See the docs and link or link.", speech("See [the docs](https://example.com/a?b=c) and https://example.com/x or <https://example.com/y>."))
    }

    @Test fun imagesReadAsAltText() {
        assertEquals("A chart", speech("![A chart](https://example.com/c.png)"))
    }

    @Test fun headingsAndListItemsEndInPunctuationForPauses() {
        assertEquals("Plan.\n\nFirst step.\n\nSecond step.\n\nThird.", speech("# Plan\n\n- First step\n* Second step\n1. Third"))
    }

    @Test fun emphasisMarkersGoButSnakeCaseStays() {
        assertEquals("This is bold and italic and gone, in snake_case_name.", speech("This is **bold** and _italic_ and ~~gone~~, in snake_case_name."))
    }

    @Test fun blockquoteMarkersAndRulesAreDropped() {
        assertEquals("Quoted text\n\nAfter", speech("> Quoted text\n\n---\n\nAfter"))
    }

    @Test fun tablesReadAsRowsWithoutTheSeparator() {
        val md = "| Name | Size |\n|------|------|\n| a.txt | 3 |"
        assertEquals("Name, Size.\n\na.txt, 3.", speech(md))
    }

    @Test fun htmlTagsAreDropped() {
        assertEquals("Hello world", speech("<b>Hello</b> <span class=\"x\">world</span>"))
    }

    @Test fun taskListBoxesAreDropped() {
        assertEquals("Done item.\n\nOpen item.", speech("- [x] Done item\n- [ ] Open item"))
    }

    @Test fun nothingSpeakableIsEmpty() {
        assertEquals("", speech("   \n\n---\n"))
        assertEquals("", speech(""))
    }

    @Test fun shortTextIsOneChunk() {
        assertEquals(listOf("Hello there."), SpeechText.chunks("Hello there.", 4000))
    }

    @Test fun chunksStayUnderTheLimitAndKeepEveryWord() {
        val sentence = "This is a fairly ordinary sentence of moderate length."
        val text = List(40) { sentence }.joinToString(" ")
        val chunks = SpeechText.chunks(text, 200)
        assertTrue(chunks.size > 1)
        assertTrue(chunks.all { it.length <= 200 })
        assertEquals(text.split(' ').filter { it.isNotEmpty() }, chunks.flatMap { it.split(' ') }.filter { it.isNotEmpty() })
    }

    @Test fun aSingleHugeSentenceIsSplitAtWords() {
        val text = List(300) { "word$it" }.joinToString(" ")
        val chunks = SpeechText.chunks(text, 120)
        assertTrue(chunks.all { it.length <= 120 })
        assertEquals(text, chunks.joinToString(" "))
    }

    @Test fun anUnbrokenStringIsHardSplit() {
        val chunks = SpeechText.chunks("x".repeat(1000), 100)
        assertTrue(chunks.all { it.length <= 100 })
        assertEquals(1000, chunks.sumOf { it.length })
    }

    @Test fun paragraphsFillChunksBeforeSplitting() {
        val chunks = SpeechText.chunks("Short one.\n\nShort two.", 4000)
        assertEquals(1, chunks.size)
        assertFalse(chunks.single().contains("\n"))
    }
}
