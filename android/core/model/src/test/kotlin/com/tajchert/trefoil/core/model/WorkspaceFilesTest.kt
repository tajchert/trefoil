package com.tajchert.trefoil.core.model

import org.junit.Assert.*
import org.junit.Test

class WorkspaceFilesTest {
    private fun file(path: String) = WorkspaceEntry(path, isDirectory = false)
    private fun dir(path: String) = WorkspaceEntry(path, isDirectory = true)

    @Test fun foldersComeFirstThenNaturalOrder() {
        val sorted = listOf(file("a10.txt"), file("a2.txt"), dir("zeta"), file("B.txt"), dir("Alpha"), file("a1.txt"))
            .sortedWith(WorkspaceEntryOrder).map { it.path }
        assertEquals(listOf("Alpha", "zeta", "a1.txt", "a2.txt", "a10.txt", "B.txt"), sorted)
    }

    @Test fun flattenShowsOnlyOpenLoadedDirectories() {
        val directories = mapOf(
            "" to listOf(file("README.md"), dir("src")),
            "src" to listOf(file("src/b.kt"), dir("src/ui"), file("src/a.kt")),
            "src/ui" to listOf(file("src/ui/Screen.kt")),
        )
        val closed = flattenWorkspaceTree(directories, emptySet())
        assertEquals(listOf("src", "README.md"), closed.map { it.entry.path })
        assertEquals(listOf(0, 0), closed.map { it.depth })
        val open = flattenWorkspaceTree(directories, setOf("src", "src/ui"))
        assertEquals(listOf("src", "src/ui", "src/ui/Screen.kt", "src/a.kt", "src/b.kt", "README.md"), open.map { it.entry.path })
        assertEquals(listOf(0, 1, 2, 1, 1, 0), open.map { it.depth })
        assertTrue(open.first().expanded)
    }

    @Test fun anOpenDirectoryWithoutItsListingShowsLoadingAndNoChildren() {
        val rows = flattenWorkspaceTree(mapOf("" to listOf(dir("src"))), setOf("src"), loading = setOf("src"))
        assertEquals(1, rows.size)
        assertTrue(rows.single().expanded && rows.single().loading)
    }

    @Test fun aListingThatRepeatsAnAncestorDoesNotLoopForever() {
        val directories = mapOf("" to listOf(dir("a")), "a" to listOf(dir("a")))
        val rows = flattenWorkspaceTree(directories, setOf("a"))
        assertEquals(listOf("a", "a"), rows.map { it.entry.path })
    }

    @Test fun fileKindsFollowTheExtension() {
        assertEquals(WorkspaceFileKind.Markdown, workspaceFileKind("docs/README.MD"))
        assertEquals(WorkspaceFileKind.Html, workspaceFileKind("out/index.html"))
        assertEquals(WorkspaceFileKind.Svg, workspaceFileKind("logo.svg"))
        assertEquals(WorkspaceFileKind.Image, workspaceFileKind("a/b.PNG"))
        assertEquals(WorkspaceFileKind.Unsupported, workspaceFileKind("a.zip"))
        listOf("book.m4b", "ring.m4r").forEach { assertEquals(WorkspaceFileKind.Unsupported, workspaceFileKind(it)) }
        assertEquals(WorkspaceFileKind.Text, workspaceFileKind("Makefile"))
        assertEquals(WorkspaceFileKind.Text, workspaceFileKind("src/Main.kt"))
    }

    @Test fun mentionsAreAlwaysQuoted() {
        assertEquals("@\"src/Main.kt\"", workspaceFileMention("src/Main.kt"))
        assertEquals("@\"src/Main.kt\"", workspaceFileMention("./src/Main.kt"))
        assertEquals("@\"notes.\"", workspaceFileMention("notes."))
        assertEquals("@\"my docs/a b.md\"", workspaceFileMention("my docs/a b.md"))
        assertEquals("@\"x@2x.png\"", workspaceFileMention("x@2x.png"))
        assertEquals("@\"a\\\"b\"", workspaceFileMention("a\"b"))
        assertNull(workspaceFileMention(""))
        assertNull(workspaceFileMention("a\nb"))
    }
}
