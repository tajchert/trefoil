package com.tajchert.trefoil.ui

import org.junit.Assert.*
import org.junit.Test

class MarkdownContentTest {
    private val userTable = """
        | Branch | Contents |
        | --- | --- |
        | `custom` | Upstream `main` plus one commit: the custom build flavor, `fork/` scripts and `FORK.md` |
        | `t3/custom-t3-remote-adb` | `custom` plus one commit with the Android sharing feature |
    """.trimIndent()

    @Test fun usersTableParsesIntoHeaderAndRows() {
        val table = parseMarkdown(userTable).single() as MdNode.Table
        assertEquals(listOf("Branch", "Contents"), table.header)
        assertEquals(2, table.rows.size)
        assertEquals("`custom`", table.rows[0][0])
        assertEquals("`custom` plus one commit with the Android sharing feature", table.rows[1][1])
        assertEquals(listOf(MdAlign.Start, MdAlign.Start), table.align)
    }

    @Test fun alignmentColonsAreRead() {
        val table = parseMarkdown("|a|b|c|d|\n|:---|:---:|---:|---|\n|1|2|3|4|").single() as MdNode.Table
        assertEquals(listOf(MdAlign.Start, MdAlign.Center, MdAlign.End, MdAlign.Start), table.align)
    }

    @Test fun escapedPipesStayInsideTheCell() {
        val table = parseMarkdown("| a | b |\n|---|---|\n| x \\| y | z |").single() as MdNode.Table
        assertEquals(listOf("x | y", "z"), table.rows.single())
    }

    @Test fun raggedRowsArePaddedAndTrimmed() {
        val table = parseMarkdown("| a | b | c |\n|---|---|---|\n| 1 |\n| 1 | 2 | 3 | 4 | 5 |").single() as MdNode.Table
        assertEquals(listOf("1", "", ""), table.rows[0])
        assertEquals(listOf("1", "2", "3"), table.rows[1])
    }

    @Test fun tableDirectlyAfterParagraphIsSplitOut() {
        val nodes = parseMarkdown("Here is the summary:\n$userTable")
        assertEquals(MdNode.Paragraph("Here is the summary:"), nodes[0])
        assertTrue(nodes[1] is MdNode.Table)
    }

    @Test fun tableInsideCodeFenceStaysCode() {
        val nodes = parseMarkdown("```\n| a | b |\n|---|---|\n| 1 | 2 |\n```")
        assertEquals(1, nodes.size)
        assertTrue(nodes.single() is MdNode.Code)
    }

    @Test fun headerWithoutPipeOrMismatchedSeparatorIsNotATable() {
        assertTrue(parseMarkdown("Title\n---").none { it is MdNode.Table })
        assertTrue(parseMarkdown("| a | b |\n|---|").none { it is MdNode.Table })
    }

    @Test fun headingsListsQuotesAndRules() {
        val nodes = parseMarkdown("## Plan\n\n- one\n  - nested\n- [x] done\n- [ ] todo\n\n1. first\n2. second\n\n> quoted\n> more\n\n---")
        assertEquals(MdNode.Heading(2, "Plan"), nodes[0])
        val list = nodes[1] as MdNode.ListBlock
        assertEquals(listOf(0, 1, 0, 0), list.items.map { it.depth })
        assertEquals(listOf(null, null, true, false), list.items.map { it.checked })
        assertEquals(listOf("1.", "2."), (nodes[2] as MdNode.ListBlock).items.map { it.marker })
        assertEquals(MdNode.Quote("quoted\nmore"), nodes[3])
        assertEquals(MdNode.Rule, nodes[4])
    }

    @Test fun onlyHttpLinksAreTappable() {
        assertTrue(isSafeLink("https://example.com"))
        assertTrue(isSafeLink("http://example.com"))
        assertFalse(isSafeLink("javascript:alert(1)"))
        assertFalse(isSafeLink("intent://x"))
    }

    @Test fun bareUrlsAreFoundWithoutTrailingPunctuation() {
        fun urls(text: String) = bareUrlRanges(text).map { text.substring(it) }
        assertEquals(listOf("https://example.com/a?b=1&c=2#d"), urls("See https://example.com/a?b=1&c=2#d."))
        assertEquals(listOf("https://github.com/o/r/pull/12"), urls("(PR https://github.com/o/r/pull/12)"))
        assertEquals(listOf("https://en.wikipedia.org/wiki/Trefoil_(knot)"), urls("https://en.wikipedia.org/wiki/Trefoil_(knot), then"))
        assertEquals(listOf("http://a.io", "https://b.io/x_y_z"), urls("http://a.io and **https://b.io/x_y_z**"))
        assertEquals(emptyList<String>(), urls("no link: https:// or xhttps://a.io or ftp://a.io"))
    }

    @Test fun tableColumnsKeepNaturalWidthWhenTheyFit() {
        assertArrayEquals(intArrayOf(100, 150), tableColumnWidths(intArrayOf(100, 150), intArrayOf(80, 60), 400))
    }

    @Test fun tableColumnsShrinkTowardTheirLongestWordToFit() {
        val widths = tableColumnWidths(intArrayOf(180, 600), intArrayOf(180, 90), 370)
        assertEquals(370, widths.sum())
        assertEquals(180, widths[0])
        assertTrue(widths[1] >= 90)
    }

    @Test fun tableScrollsOnlyWhenEvenTightestColumnsOverflow() {
        assertArrayEquals(intArrayOf(200, 250), tableColumnWidths(intArrayOf(280, 280), intArrayOf(200, 250), 370))
    }

    @Test fun standaloneImageBecomesItsOwnBlock() {
        val nodes = parseMarkdown("Here is the clipping:\n\n![](/Users/me/h4b spisok_1910.jpg)\n\nNext.")
        assertEquals(listOf(MdNode.Paragraph("Here is the clipping:"), MdNode.Image("", "/Users/me/h4b spisok_1910.jpg"), MdNode.Paragraph("Next.")), nodes)
    }

    @Test fun trailingAndMidSentenceImagesSplitTheParagraph() {
        assertEquals(listOf(MdNode.Paragraph("Screenshot:"), MdNode.Image("shot", "/tmp/a.png")), parseMarkdown("Screenshot:\n![shot](/tmp/a.png)"))
        assertEquals(listOf(MdNode.Paragraph("See"), MdNode.Image("a", "/tmp/a b.png"), MdNode.Paragraph("for details.")),
            parseMarkdown("See ![a](</tmp/a b.png> \"title\") for details."))
    }

    @Test fun consecutiveImagesStack() {
        assertEquals(listOf(MdNode.Image("", "/tmp/a.png"), MdNode.Image("", "/tmp/b.png")), parseMarkdown("![](/tmp/a.png)\n![](/tmp/b.png)"))
    }

    @Test fun codeEscapesAndPartialImagesStayText() {
        assertEquals(listOf(MdNode.Paragraph("`![](/tmp/a.png)` and \\![x](/tmp/b.png)")), parseMarkdown("`![](/tmp/a.png)` and \\![x](/tmp/b.png)"))
        assertEquals(listOf(MdNode.Paragraph("Loading ![x](/tmp/a")), parseMarkdown("Loading ![x](/tmp/a"))
    }

    @Test fun aLinkWithoutADestinationShowsItsLabel() {
        assertEquals("Ready! and docs", inlinePlainText("[Ready!]() and [docs]( )"))
        assertEquals("bold", inlinePlainText("[**bold**]()"))
        assertEquals("[label]()", inlinePlainText("`[label]()`"))
        assertEquals("![chart]()", inlinePlainText("![chart]()"))
    }

    @Test(timeout = 2_000)
    fun anUnclosedLinkBeforeALongBlankRunParsesInLinearTime() {
        val text = "call f[i](" + " ".repeat(60_000) + "\nend"
        assertTrue(inlinePlainText(text).startsWith("call f[i]("))
    }

    @Test fun inlineCodeClosesOnABacktickRunOfTheSameLength() {
        assertEquals("a`b and `x`", inlinePlainText("``a`b`` and `` `x` ``"))
        assertEquals(" a ", inlinePlainText("`  a  `"))
        assertEquals(" a", inlinePlainText("` a`"))
        assertEquals("``a`", inlinePlainText("``a`"))
        assertEquals("`code", inlinePlainText("\\``code`"))
        // Markup after a span still parses, whichever group it lands in.
        assertEquals("c b l u", inlinePlainText("``c`` **b** [l](https://example.test) *u*"))
    }

    @Test fun anImageInsideADoubleBacktickSpanStaysText() {
        val text = "``a ` ![](/tmp/a.png)``"
        assertEquals(listOf(MdNode.Paragraph(text)), parseMarkdown(text))
        assertEquals("a ` ![](/tmp/a.png)", inlinePlainText(text))
        assertEquals(listOf(MdNode.Paragraph("`` x ``"), MdNode.Image("", "/tmp/b.png")), parseMarkdown("`` x `` ![](/tmp/b.png)"))
    }

    @Test fun listAndTableImagesRenderAsTheirLabel() {
        val list = parseMarkdown("- first ![](/tmp/dir/shot.png)\n- ![Chart](/tmp/c.png)").single() as MdNode.ListBlock
        assertEquals("first shot.png", inlinePlainText(list.items[0].text))
        assertEquals("Chart", inlinePlainText(list.items[1].text))
        val table = parseMarkdown("| a |\n|---|\n| ![](https://example.test/x/pic.png?s=1) |").single() as MdNode.Table
        assertEquals("pic.png", inlinePlainText(table.rows.single().single()))
    }

    @Test fun imagesInsideLinksAndEmphasisStayInline() {
        assertEquals(listOf(MdNode.Paragraph("[![](/a.png)](https://x)")), parseMarkdown("[![](/a.png)](https://x)"))
        assertEquals(listOf(MdNode.Paragraph("**Figure: ![](/a.png)**")), parseMarkdown("**Figure: ![](/a.png)**"))
        assertEquals("badge.png", inlinePlainText("[![](/tmp/badge.png)](https://x)"))
        assertEquals("Figure: a.png", inlinePlainText("**Figure: ![](/tmp/a.png)**"))
    }

    @Test fun destinationsAllowBalancedParensAndQuotedTitles() {
        assertEquals(listOf(MdNode.Image("", "/tmp/file(1).png")), parseMarkdown("![](/tmp/file(1).png)"))
        assertEquals(listOf(MdNode.Image("", "/Users/me/Screenshot at 14.00 (2).png")), parseMarkdown("![](/Users/me/Screenshot at 14.00 (2).png)"))
        assertEquals(listOf(MdNode.Image("", "/a/h4b spisok.jpg")), parseMarkdown("![](/a/h4b spisok.jpg 'Clip')"))
    }

    @Test fun dedupFollowsWhatTheScreenDraws() {
        fun refs(md: String) = inlineImageReferences(md).map { it.path }
        assertEquals(listOf("/tmp/a.png"), refs("Text\n  ![](/tmp/a.png)"))                 // indented paragraph line is still a paragraph
        assertEquals(listOf("/tmp/b.png"), refs("\\\\![](/tmp/b.png)"))                   // escaped backslash, then a real image
        assertEquals(emptyList<String>(), refs("\\![](/tmp/c.png)"))                      // escaped image is text
        assertEquals(emptyList<String>(), refs("`![](/tmp/d.png)`"))                       // inline code
        assertEquals(listOf("/tmp/e.png"), refs("a | b ![](/tmp/e.png)"))                  // a pipe outside a table
        assertEquals(emptyList<String>(), refs("![](\n\n/tmp/f.png)"))                      // no destination across a blank line
        assertEquals(emptyList<String>(), refs("```\n![](/tmp/g.png)\n``` x\n```"))         // fence closer with trailing text
        assertEquals(emptyList<String>(), refs("- ![](/tmp/h.png)\n\n> ![](/tmp/i.png)"))    // labels, not drawn
        assertEquals(listOf("/tmp/j.png", "/tmp/k.png"), refs("![](/tmp/j.png)\n![](https://x/y.png)\n![](/tmp/k.png) ![](/tmp/j.png)"))
    }

    @Test fun longUnclosedImageLinesStayFast() {
        val started = System.nanoTime()
        listOf("![](/" + "a ".repeat(12_000), "![x](" + "b".repeat(24_000), "![](".repeat(6_000)).forEach { parseMarkdown(it); inlinePlainText(it) }
        assertTrue("took ${(System.nanoTime() - started) / 1_000_000} ms", System.nanoTime() - started < 1_000_000_000)
    }
}
