package com.tajchert.trefoil.core.model

import org.junit.Assert.*
import org.junit.Test

class MarkdownImagesTest {
    @Test fun absoluteHostPathsResolve() {
        assertEquals("/Users/me/shot.png", markdownImageHostPath("/Users/me/shot.png"))
        assertEquals("/Users/me/my shot.png", markdownImageHostPath("</Users/me/my shot.png>"))
        assertEquals("/Users/me/my shot.png", markdownImageHostPath("/Users/me/my%20shot.png"))
        assertEquals("/Users/me/shot.png", markdownImageHostPath("file:///Users/me/shot.png"))
        assertEquals("/Users/me/shot.png", markdownImageHostPath("file://localhost/Users/me/shot.png"))
        assertEquals("/Users/me/shot.png", markdownImageHostPath("/Users/me/shot.png?q=1#frag"))
        assertEquals("/Users/me/a+b.png", markdownImageHostPath("/Users/me/a+b.png"))
    }

    @Test fun everythingElseIsNull() {
        listOf("~/x.png", "http://example.test/x.png", "https://example.test/x.png", "data:image/png;base64,AAAA", "javascript:alert(1)",
            "images/x.png", "./x.png", "x.png", "", "#frag", "?q", "file://server/share/x.png", "//example.test/x.png",
            "/Users/me/folder/", "/Users/me/folder", "/Users/me/../x.png").forEach { assertNull(it, markdownImageHostPath(it)) }
    }

    @Test fun inlineReferencesKeepOrderDeduplicateAndSkipCode() {
        val message = ConversationMessage("m", "assistant", """
            Here is the clipping:

            ![](/Users/me/research/zrodla/H4/h4b spisok_1910.jpg)

            Then ![second](</tmp/b c.png> "title") and again ![](/Users/me/research/zrodla/H4/h4b%20spisok_1910.jpg).

            ```
            ![](/tmp/in-fence.png)
            ```

                ![](/tmp/indented.png)

            Inline `![](/tmp/code.png)` and ![web](https://example.test/x.png) and ![rel](x.png).
        """.trimIndent())
        val refs = message.inlineImageReferences()
        assertEquals(listOf("/Users/me/research/zrodla/H4/h4b spisok_1910.jpg", "/tmp/b c.png"), refs.map { it.path })
        assertEquals("h4b spisok_1910.jpg", refs.first().fileName)
    }

    @Test fun inlineReferenceIdentityMatchesRemoteFiles() {
        val message = ConversationMessage("m", "assistant", "Look:\n\n![a](</tmp/my shot.png>)\n\nAnd [notes](/tmp/notes.txt).")
        val inline = message.inlineImageReferences().single()
        val remote = message.remoteFiles()
        assertEquals(listOf("/tmp/my shot.png", "/tmp/notes.txt"), remote.map { it.path })
        assertEquals(remote.first(), inline)
        assertEquals(remote.first().identity, inline.identity)
    }

    @Test fun listQuoteAndTableImagesStayInTheTrailingList() {
        val message = ConversationMessage("m", "assistant", "- ![](/tmp/list.png)\n\n> ![](/tmp/quote.png)\n\n| a |\n|---|\n| ![](/tmp/cell.png) |")
        assertTrue(message.inlineImageReferences().isEmpty())
        // A `>` line reads as a shell prompt to remoteFiles, so a quoted path was never a card.
        assertEquals(listOf("/tmp/list.png", "/tmp/cell.png"), message.remoteFiles().map { it.path })
    }

    @Test fun userMessagesHaveNoInlineImages() {
        assertTrue(ConversationMessage("m", "user", "![](/tmp/x.png)").inlineImageReferences().isEmpty())
    }
}
