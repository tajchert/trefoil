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

    @Test fun remoteFilesReadImageDestinationsLikeTheHostPathParser() {
        val message = ConversationMessage("m", "assistant", """
            Look:

            ![a](</tmp/my shot.png>) ![](/tmp/file(1).png) ![](/Users/me/Screenshot at 14.00 (2).png)
            ![](/a/h4b spisok.jpg 'Clip') ![](/tmp/x%20y.png "t")
        """.trimIndent())
        assertEquals(listOf("/tmp/my shot.png", "/tmp/file(1).png", "/Users/me/Screenshot at 14.00 (2).png", "/a/h4b spisok.jpg", "/tmp/x y.png"),
            message.remoteFiles().map { it.path })
        assertEquals(RemoteFileReference(path = "/tmp/my shot.png", fileName = "my shot.png"), message.remoteFiles().first())
    }

    @Test fun destinationsNeverSpanLines() {
        assertEquals(listOf("/tmp/b.png"), ConversationMessage("m", "assistant", "![](/tmp/a b\n\n/tmp/b.png)").remoteFiles().map { it.path })
    }

    @Test fun fenceCloserWithTrailingTextKeepsTheFenceOpen() {
        val message = ConversationMessage("m", "assistant", "```\n![](/tmp/a.png)\n``` not a closer\n![](/tmp/b.png)\n```\n![](/tmp/c.png)")
        assertEquals(listOf("/tmp/c.png"), message.remoteFiles().map { it.path })
    }

    @Test fun longUnclosedLinesStayFast() {
        val lines = listOf("![](/" + "a ".repeat(12_000), "![x](" + "b".repeat(24_000), "[" + "![](".repeat(6_000), "![](/x " + "'".repeat(24_000))
        val started = System.nanoTime()
        lines.forEach { ConversationMessage("m", "assistant", it).remoteFiles() }
        assertTrue("took ${(System.nanoTime() - started) / 1_000_000} ms", System.nanoTime() - started < 400_000_000)
    }
}
