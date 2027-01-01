package com.tajchert.trefoil.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FileLinksTest {
    private val root = "/Users/me/repo"

    private fun resolve(href: String, cwd: String? = root) = workspaceFileLinkPath(href, cwd)

    @Test fun relativeAndAbsolutePathsInsideTheWorkspace() {
        assertEquals("src/a.ts", resolve("src/a.ts"))
        assertEquals("src/a.ts", resolve("./src/a.ts"))
        assertEquals("a.ts", resolve("a.ts"))
        assertEquals("src/b.ts", resolve("src/x/../b.ts"))
        assertEquals("src/a.ts", resolve("$root/src/a.ts"))
        assertEquals("src/a.ts", resolve("file://$root/src/a.ts"))
        assertEquals("src/a.ts", resolve("file://localhost$root/src/a.ts"))
        assertEquals("docs/my file.md", resolve("docs/my%20file.md"))
        assertEquals("Makefile", resolve("Makefile"))
        assertEquals(".gitignore", resolve(".gitignore"))
        assertEquals("src/a.ts", resolve("C:\\work\\repo\\src\\a.ts", "c:\\work\\repo"))
    }

    @Test fun spacesAroundTheWorkspaceRootAreKept() {
        assertEquals("a.kt", resolve("src/../a.kt", "/work/app "))
        assertEquals("a.kt", resolve("/work/app%20/a.kt", "/work/app "))
        assertNull(resolve("/work/app/a.kt", "/work/app "))
        assertNull(resolve("src/a.kt", "  "))
    }

    @Test fun angleBracketWrappersAreStrippedAndStrayOnesRejected() {
        assertEquals("src/a.ts", resolve("<$root/src/a.ts>"))
        assertEquals("src/a.ts", resolve("<src/a.ts:4>"))
        listOf("<https://example.com/a.ts>", "<intent://host/path>", "<javascript:alert(1)>", "<<src/a.ts>>", "<src/a.ts", "src/a.ts>", "src/<a>.ts")
            .forEach { assertNull(it, resolve(it)) }
        assertEquals("https://example.com/a.ts", unwrapLinkDestination("<https://example.com/a.ts>"))
    }

    @Test fun aLinkedNameEndingInAVersionStaysAFile() {
        for (href in listOf("bin/python3.12", "releases/v1.2", "logs/build-2.0-rc1")) assertEquals(href, resolve(href))
    }

    @Test fun positionsAndQueriesAreDropped() {
        assertEquals("src/a.ts", resolve("src/a.ts:12"))
        assertEquals("a.ts", resolve("a.ts:12:4"))
        assertEquals("src/a.ts", resolve("src/a.ts:3-9"))
        assertEquals("src/a.ts", resolve("src/a.ts#L5-L9"))
        assertEquals("src/a.ts", resolve("src/a.ts?plain=1"))
    }

    @Test fun nothingOutsideTheWorkspaceResolves() {
        listOf(
            "../secret.txt", "src/../../secret.txt", "%2e%2e/secret.txt", "src/%2E%2E/%2e%2e/x.txt", "..%2fsecret.txt", "..\\secret.txt",
            "/etc/passwd", "/Users/me/repo-other/a.ts", "$root/../a.ts", "file:///etc/hosts", "file://server/share/a.ts",
            "//server/share/a.ts", "\\\\server\\share\\a.ts", "~/.ssh/id_rsa", "D:\\x\\a.ts", root, "$root/", ".", "..", "src/",
            "a%00.txt", "a%0a.txt",
        ).forEach { assertNull(it, resolve(it)) }
    }

    @Test fun otherSchemesAndNonFilesNeverResolve() {
        listOf(
            "https://example.com/a.ts", "http://example.com", "HTTPS://x.dev/a", "mailto:me@example.com", "tel:123", "javascript:alert(1)",
            "intent://a#Intent;end", "content://media/1", "data:text/plain,hi", "market://details?id=a", "t3://thread/1", "file:relative.txt",
            "example.com", "example.com/path/a.html", "#section", "", "   ", "word",
        ).forEach { assertNull(it, resolve(it)) }
        assertNull(resolve("src/a.ts", null))
        assertNull(resolve("src/a.ts", ""))
    }

    private fun turn(count: Int, vararg paths: String, total: Int? = null, status: CheckpointStatus = CheckpointStatus.Ready) =
        ThreadCheckpoint("c$count", count, status, paths.map { CheckpointFile(it, "modified", 1, 0) }, total?.let { CheckpointFileTotals(it, 1, 0) })

    private fun find(path: String, vararg turns: ThreadCheckpoint) = findLatestTurnChangingFile(turns.toList(), path)?.let { it.turnCount to it.path }

    @Test fun latestTurnWins() {
        assertEquals(2 to "src/a.ts", find("src/a.ts", turn(1, "src/a.ts"), turn(2, "src/a.ts"), turn(3, "b.ts")))
        assertEquals(1 to "src/a.ts", find("./src/a.ts", turn(1, "src/a.ts")))
        assertNull(find("src/a.ts", turn(1, "src/b.ts")))
        assertNull(find("a.ts"))
    }

    @Test fun bareNamesNeedExactlyOneMatch() {
        assertEquals(1 to "src/user.ts", find("user.ts", turn(1, "src/user.ts")))
        // Never falls back to an older turn past an ambiguous one.
        assertNull(find("user.ts", turn(1, "src/user.ts"), turn(2, "a/user.ts", "b/user.ts")))
        assertNull(find("src/user.ts", turn(1, "x/src/user.ts")))
    }

    @Test fun truncatedTurnsHideOlderOnesAndSuffixMatches() {
        assertNull(find("src/a.ts", turn(1, "src/a.ts"), turn(2, "b.ts", total = 500)))
        assertNull(find("a.ts", turn(1, "src/a.ts", total = 500)))
        assertEquals(1 to "src/a.ts", find("src/a.ts", turn(1, "src/a.ts", total = 500)))
    }

    @Test fun staleTurnsAreIgnored() {
        assertEquals(1 to "a.ts", find("a.ts", turn(1, "a.ts"), turn(2, "a.ts", status = CheckpointStatus.Stale)))
    }

    @Test fun basenameMatchPrefersExactCaseThenAUniqueFolded() {
        fun file(path: String) = WorkspaceEntry(path, false)
        assertEquals("b/User.ts", pickWorkspaceBasenameMatch("User.ts", listOf(file("a/user.ts"), file("b/User.ts"))))
        assertEquals("a/user.ts", pickWorkspaceBasenameMatch("User.ts", listOf(file("a/user.ts"), WorkspaceEntry("b/User.ts", true))))
        assertNull(pickWorkspaceBasenameMatch("User.ts", listOf(file("a/user.ts"), file("b/USER.ts"))))
    }

    @Test fun aLineRangeWrittenWithAnEnDashOpensTheFile() {
        assertEquals("src/a.ts", workspaceFileLinkPath("src/a.ts:12\u201320", "/repo"))
        assertEquals("src/a.ts", workspaceFileLinkPath("src/a.ts:12%E2%80%9320", "/repo"))
    }
}
