package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** `projects.listEntries`, `projects.searchEntries` and `projects.readFile` wire shapes (protocol/WORKSPACE_FILES.md). */
class WorkspaceFilesWireTest {
    private fun fixture(name: String): JsonElement {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "protocol/fixtures/$name").isFile) dir = dir.parentFile
        return Json.parseToJsonElement(File(dir ?: error("Fixture $name not found"), "protocol/fixtures/$name").readText())
    }
    private fun json(value: String) = Json.parseToJsonElement(value).jsonObject
    private fun failureOf(block: () -> Unit): WorkspaceFilesFailure =
        (runCatching(block).exceptionOrNull() as? WorkspaceFilesException ?: error("expected a WorkspaceFilesException")).failure

    @Test fun listFixtureKeepsUsableRowsAndSkipsUnknownOnes() {
        val listing = workspaceListing(fixture("workspace-list-entries.json"))
        assertEquals(listOf("src", "docs", "README.md", "build.log"), listing.entries.map { it.path })
        assertEquals(listOf(true, true, false, false), listing.entries.map { it.isDirectory })
        assertEquals(listOf(false, true, false, true), listing.entries.map { it.ignored })
        assertTrue(listing.truncated)
    }

    @Test fun absentTruncatedReadsAsFalseAndNestedPathsKeepTheirParent() {
        val listing = workspaceListing(json("""{"entries":[{"path":"a/b/c.txt","kind":"file"}]}"""))
        assertFalse(listing.truncated)
        assertEquals("c.txt", listing.entries.single().name)
        assertEquals("a/b", listing.entries.single().parent)
        assertEquals("", WorkspaceEntry("top.txt", false).parent)
    }

    @Test fun malformedListRepliesAreScopedFailures() {
        assertEquals(WorkspaceFilesFailure.Unavailable, failureOf { workspaceListing(json("{}")) })
        assertEquals(WorkspaceFilesFailure.Unavailable, failureOf { workspaceListing(JsonArray(emptyList())) })
    }

    @Test fun readFixturesDecodeAndToleratesAdditiveFields() {
        val file = workspaceFileContent(fixture("workspace-read-file.json"), "ignored")
        assertEquals("src/Main.kt", file.relativePath)
        assertTrue(file.contents.startsWith("fun main()"))
        assertEquals(36L, file.byteLength)
        assertFalse(file.truncated)
        val big = workspaceFileContent(fixture("workspace-read-file-truncated.json"), "big.log")
        assertTrue(big.truncated && big.readOnly)
        assertEquals(5_242_880L, big.byteLength)
        assertEquals("Content never reaches logs", "WorkspaceFileContent(content=***)", big.toString())
    }

    @Test fun readNeedsContentsAndAMissingFileIsMissing() {
        assertEquals(WorkspaceFilesFailure.Unavailable, failureOf { workspaceFileContent(json("""{"relativePath":"a"}"""), "a") })
        assertEquals(WorkspaceFilesFailure.Missing, failureOf { workspaceFileContent(json("""{"relativePath":"a","contents":"","exists":false}"""), "a") })
        val bare = workspaceFileContent(json("""{"contents":"héllo"}"""), "req.txt")
        assertEquals("req.txt", bare.relativePath)
        assertEquals("Size defaults to UTF-8 bytes", 6L, bare.byteLength)
    }

    @Test fun payloadsMatchTheContract() {
        assertEquals(json("""{"cwd":"/w","directoryPath":""}"""), workspaceListPayload("/w", ""))
        // A folder name may begin or end with a space (T3 a6d5ca38585).
        assertEquals(json("""{"cwd":" /w ","directoryPath":""}"""), workspaceListPayload(" /w ", ""))
        assertEquals(json("""{"cwd":"/w","directoryPath":"src/app"}"""), workspaceListPayload("/w", "src/app"))
        assertEquals(json("""{"cwd":"/w","query":"main","limit":200}"""), workspaceSearchPayload("/w", " main ", 5_000))
        assertEquals(1, workspaceSearchPayload("/w", "q", 0)["limit"]!!.jsonPrimitive.int)
        assertEquals(256, workspaceSearchPayload("/w", "x".repeat(400), 10)["query"]!!.jsonPrimitive.content.length)
        assertEquals(json("""{"cwd":"/w","relativePath":"a b/c.txt"}"""), workspaceReadPayload("/w", "a b/c.txt"))
        assertEquals(WorkspaceFilesFailure.Missing, failureOf { workspaceListPayload("  ", "") })
        assertEquals(WorkspaceFilesFailure.NotAFile, failureOf { workspaceReadPayload("/w", "") })
        assertEquals(WorkspaceFilesFailure.NotAFile, failureOf { workspaceReadPayload("/w", "a\u0000b") })
        assertEquals(WorkspaceFilesFailure.NotAFile, failureOf { workspaceReadPayload("/w", "x".repeat(5_000)) })
    }

    @Test fun absoluteAndParentRowsAreSkippedNotTrimmedIntoTheWorkspace() {
        val listing = workspaceListing(json("""{"entries":[
            {"path":"/etc/passwd","kind":"file"},{"path":"\\share\\x","kind":"file"},{"path":"a/../../b","kind":"file"},{"path":"..","kind":"directory"},
            {"path":"src/","kind":"directory"},{"path":"src/ok.kt","kind":"file"}]}"""))
        assertEquals(listOf("src", "src/ok.kt"), listing.entries.map { it.path })
    }

    @Test fun absoluteAndParentRequestPathsAreRefusedBeforeSending() {
        assertEquals(WorkspaceFilesFailure.NotAFile, failureOf { workspaceReadPayload("/repo", "/etc/passwd") })
        assertEquals(WorkspaceFilesFailure.NotAFile, failureOf { workspaceReadPayload("/repo", "a/../../x") })
        assertEquals(WorkspaceFilesFailure.NotAFile, failureOf { workspaceListPayload("/repo", "../up") })
        assertEquals(WorkspaceFilesFailure.NotAFile, failureOf { workspaceListPayload("/repo", "/abs") })
        workspaceReadPayload("/repo", "a/b..c/d.kt")
    }

    @Test fun typedFailuresMapWithoutLeakingServerText() {
        fun rejection(tag: String, error: String) = workspaceRejection(tag, json(error))
        assertEquals(WorkspaceFilesFailure.OutsideWorkspace, rejection("projects.readFile", """{"_tag":"ProjectReadFileError","failure":"workspace_path_outside_root","message":"/Users/x/secret"}""").failure)
        assertEquals(WorkspaceFilesFailure.OutsideWorkspace, rejection("projects.readFile", """{"_tag":"ProjectReadFileError","failure":"resolved_path_outside_root"}""").failure)
        assertEquals(WorkspaceFilesFailure.NotAFile, rejection("projects.readFile", """{"_tag":"ProjectReadFileError","failure":"path_not_file"}""").failure)
        assertEquals(WorkspaceFilesFailure.Binary, rejection("projects.readFile", """{"_tag":"ProjectReadFileError","failure":"binary_file"}""").failure)
        assertEquals(WorkspaceFilesFailure.Missing, rejection("projects.listEntries", """{"_tag":"ProjectListEntriesError","failure":"workspace_root_not_found"}""").failure)
        assertEquals(WorkspaceFilesFailure.Unavailable, rejection("projects.readFile", """{"_tag":"ProjectReadFileError","failure":"operation_failed","message":"EACCES /Users/x/secret"}""").failure)
        assertEquals(WorkspaceFilesFailure.NotAllowed, rejection("projects.searchEntries", """{"_tag":"EnvironmentAuthorizationError"}""").failure)
        assertEquals(WorkspaceFilesFailure.Unavailable, workspaceRejection("projects.listEntries", null).failure)
        val message = rejection("projects.readFile", """{"_tag":"ProjectReadFileError","failure":"operation_failed","message":"EACCES /Users/x/secret"}""").message.orEmpty()
        assertFalse("Server text names host paths", message.contains("/Users"))
    }

    @Test fun disconnectedClientRefusesWithoutSendingAnything() = runBlocking<Unit> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val client = T3Client(scope)
            val calls = listOf<suspend () -> Any>(
                { client.listWorkspaceEntries("env", "/w", "") },
                { client.searchWorkspaceEntries("env", "/w", "q") },
                { client.readWorkspaceFile("env", "/w", "a.txt") },
            )
            for (call in calls) {
                val error = runCatching { call() }.exceptionOrNull() as? WorkspaceFilesException
                assertEquals(WorkspaceFilesFailure.Offline, error?.failure)
            }
        } finally {
            scope.cancel()
        }
    }
}
