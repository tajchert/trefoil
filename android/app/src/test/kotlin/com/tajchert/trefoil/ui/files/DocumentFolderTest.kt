package com.tajchert.trefoil.ui.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DocumentFolderTest {
    private fun path(destination: String, document: String = "docs/guide/README.md") = documentLinkPath(destination, "/repo", document)

    @Test fun relativeDestinationsStartAtTheDocumentFolder() {
        assertEquals("docs/guide/shot.png", path("shot.png"))
        assertEquals("docs/guide/img/a b.png", path("<./img/a%20b.png>"))
        assertEquals("docs/api.md", path("../api.md#section"))
        assertEquals("README.md", path("../../README.md"))
        assertEquals("notes.md", path("notes.md", document = "README.md"))
        assertEquals("100%25 #1/a.md", path("a.md", document = "100%25 #1/README.md"))
        assertEquals("src/a.kt", path("/repo/src/a.kt"))
    }

    @Test fun aNameThatReadsLikeAHostIsNoFileUnlessWrittenAsAPath() {
        assertNull(path("example.com"))
        assertNull(path("www.example.com/page"))
        assertEquals("docs/guide/example.com", path("./example.com"))
        assertEquals("docs/example.com", path("../example.com"))
    }

    @Test fun nothingLeavesTheWorkspace() {
        listOf(
            "../../../secret.txt", "..%2F..%2F..%2Fetc/passwd", "..\\..\\..\\secret.txt", "/etc/passwd", "file:///etc/passwd",
            "~/.ssh/id_rsa", "//host/share/a.md", "https://example.com/a.png", "intent://x", "#section", "?q", "",
        ).forEach { assertNull(it, path(it)) }
    }
}
