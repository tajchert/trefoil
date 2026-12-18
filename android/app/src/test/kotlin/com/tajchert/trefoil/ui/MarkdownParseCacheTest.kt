package com.tajchert.trefoil.ui

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class MarkdownParseCacheTest {
    @Before @After fun clear() = MarkdownParseCache.reset()

    private val message = """
        # Plan

        Intro paragraph with `code`, **bold** and a [link](https://example.com/a).

        - first item
        - second item
          continued line
        - [x] done task

        > quoted
        > lines

        | Name | Value |
        | --- | ---: |
        | a | 1 |
        | b | 2 |

        ```kotlin
        fun main() {

            println("blank line inside a fence")
        }
        ```

        ![diagram](/tmp/out/diagram.png) trailing words

        ---

        ~~~
        tilde fence left open at the end
    """.trimIndent()

    @Test fun everyStreamingPrefixParsesLikeAFullParse() {
        for (end in 0..message.length) {
            val prefix = message.substring(0, end)
            assertEquals("prefix of $end chars", parseMarkdownUncached(prefix), parseMarkdown(prefix))
        }
    }

    @Test fun parsingTwiceReturnsTheSameNodes() {
        val first = parseMarkdown(message)
        val second = parseMarkdown(message)
        assertEquals(first, second)
        assertEquals(parseMarkdownUncached(message), second)
        first.zip(second).forEach { (a, b) -> assertSame(a, b) }
    }

    @Test fun onlyTheOpenLastBlockIsParsedAgainWhileStreaming() {
        parseMarkdown("First paragraph.\n\nSecond paragraph.\n\nThird starts")
        val hits = MarkdownParseCache.hits
        val misses = MarkdownParseCache.misses
        assertEquals(3, misses)
        parseMarkdown("First paragraph.\n\nSecond paragraph.\n\nThird starts and grows")
        assertEquals(2, MarkdownParseCache.hits - hits)
        assertEquals(1, MarkdownParseCache.misses - misses)
    }

    @Test fun earlierNodesKeepTheirIdentityAcrossFrames() {
        val before = parseMarkdown("One.\n\nTwo.\n\nThree")
        val after = parseMarkdown("One.\n\nTwo.\n\nThree four")
        assertSame(before[0], after[0])
        assertSame(before[1], after[1])
        assertNotEquals(before[2], after[2])
    }

    @Test fun aBlockThatStopsBeingLastIsNotParsedAgain() {
        parseMarkdown("One.\n\nTwo")
        val misses = MarkdownParseCache.misses
        parseMarkdown("One.\n\nTwo\n\nThree")
        assertEquals("only the new tail is a miss", 1, MarkdownParseCache.misses - misses)
        val hits = MarkdownParseCache.hits
        parseMarkdown("One.\n\nTwo\n\nThree and more")
        assertEquals(2, MarkdownParseCache.hits - hits)
    }

    @Test fun severalMessagesKeepTheirOpenLastBlockCached() {
        val messages = (0 until 8).map { "Intro $it.\n\nLast block of message $it" }
        messages.forEach { parseMarkdown(it) }
        val misses = MarkdownParseCache.misses
        messages.forEach { parseMarkdown(it) }
        assertEquals("every message's last block stays cached", misses, MarkdownParseCache.misses)
    }

    @Test fun theOpenBlockCacheIsBounded() {
        for (i in 0 until 500) parseMarkdown("Stable.\n\nOpen block number $i")
        // Only the main entries count here: the open blocks live in their own small LRU and never reach it unless a block follows.
        assertEquals(1, MarkdownParseCache.size)
    }

    @Test fun streamingFramesDoNotEvictFinishedBlocks() {
        parseMarkdown("Kept one.\n\nKept two.\n\nTail 0")
        for (frame in 1..2_000) parseMarkdown("Kept one.\n\nKept two.\n\nTail $frame")
        assertEquals(2, MarkdownParseCache.size)
    }

    @Test fun theCacheIsBoundedByEntries() {
        repeat(2_000) { parseMarkdown("Paragraph $it.\n\nTail") }
        assertTrue("size ${MarkdownParseCache.size}", MarkdownParseCache.size <= 512)
    }

    @Test fun theCacheIsBoundedByCharacters() {
        val big = "x".repeat(600_000)
        repeat(20) { parseMarkdown("$big$it\n\nTail") }
        val entries = MarkdownParseCache.size
        // Blocks over a quarter of the budget are never stored.
        assertEquals(0, entries)
        val medium = "y".repeat(100_000)
        repeat(60) { parseMarkdown("$medium$it\n\nTail") }
        assertTrue("size ${MarkdownParseCache.size}", MarkdownParseCache.size <= 20)
    }

    @Test fun aFenceIsPartOfTheKey() {
        val plain = parseMarkdown("text")
        val fenced = parseMarkdown("```\ntext\n```")
        assertEquals(listOf<MdNode>(MdNode.Paragraph("text")), plain)
        assertEquals(listOf<MdNode>(MdNode.Code("text", "")), fenced)
        assertEquals(plain, parseMarkdown("text"))
    }

    @Test fun plainTextSkipsTheInlineScanAndStaysIdentical() {
        assertEquals("A plain sentence, nothing special.", inlinePlainText("A plain sentence, nothing special."))
        assertEquals("snake_case_name and 2*3", inlinePlainText("snake_case_name and 2*3"))
        assertEquals("bold and code and link", inlinePlainText("**bold** and `code` and [link](https://x.dev)"))
        assertEquals("see https://example.com/a now", inlinePlainText("see https://example.com/a now"))
        assertEquals("<b> stays", inlinePlainText("<b> stays"))
        assertEquals(emptyList<IntRange>(), bareUrlRanges("no links in this sentence"))
        assertEquals(listOf(4..21), bareUrlRanges("see https://x.dev/path now"))
    }
}
