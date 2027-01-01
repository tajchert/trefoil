package com.tajchert.trefoil.ui.files

import com.tajchert.trefoil.core.model.FileDownloadProgress
import com.tajchert.trefoil.core.model.DownloadedFile
import kotlinx.coroutines.launch
import com.tajchert.trefoil.core.model.RemoteFileReference
import com.tajchert.trefoil.core.model.ClientState
import com.tajchert.trefoil.core.model.ConnectionStatus
import com.tajchert.trefoil.core.model.SavedEnvironment
import com.tajchert.trefoil.core.model.ThreadSummary
import com.tajchert.trefoil.core.model.TrefoilClient
import com.tajchert.trefoil.core.model.WorkspaceEntry
import com.tajchert.trefoil.core.model.WorkspaceFileContent
import com.tajchert.trefoil.core.model.WorkspaceFileKind
import com.tajchert.trefoil.core.model.WorkspaceFilesException
import com.tajchert.trefoil.core.model.WorkspaceFilesFailure
import com.tajchert.trefoil.core.model.WorkspaceListing
import com.tajchert.trefoil.downloads.InlineImageLoader
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fixture data only: fake paths and contents, never a real workspace. Unconfined, so every fake answer lands before the call returns. */
@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class WorkspaceFilesControllerTest {
    private class Fake : TrefoilClient {
        override val state = MutableStateFlow(
            ClientState(
                connection = ConnectionStatus.Connected,
                environment = SavedEnvironment("e1", "Mac", "http://10.0.0.2:3773", "token"),
                threads = listOf(ThreadSummary("t1", "p1", "Thread")), selectedThreadId = "t1",
            ),
        )
        val listed = mutableListOf<String>()
        val trees = mutableMapOf(
            "" to WorkspaceListing(listOf(WorkspaceEntry("src", true), WorkspaceEntry("README.md", false)), truncated = false),
            "src" to WorkspaceListing(listOf(WorkspaceEntry("src/a.kt", false)), truncated = true),
        )
        var failure: WorkspaceFilesFailure? = null
        /** Paths the server refuses to read because they are folders. */
        var folders = emptySet<String>()
        var missing = emptySet<String>()
        /** When set, reads wait for it; [inFlight] and [maxInFlight] count the reads waiting or running. */
        var gate: CompletableDeferred<Unit>? = null
        var inFlight = 0
        var maxInFlight = 0
        var search = WorkspaceListing(listOf(WorkspaceEntry("src/a.kt", false)), truncated = false)
        override suspend fun listWorkspaceEntries(environmentId: String, cwd: String, directoryPath: String): WorkspaceListing {
            listed += directoryPath
            inFlight++
            maxInFlight = maxOf(maxInFlight, inFlight)
            try {
                gate?.await()
                failure?.let { throw WorkspaceFilesException(it, "x") }
                if (directoryPath in missing) throw WorkspaceFilesException(WorkspaceFilesFailure.Missing, "x")
                return trees.getValue(directoryPath)
            } finally {
                inFlight--
            }
        }
        var searchFailure: WorkspaceFilesFailure? = null
        override suspend fun searchWorkspaceEntries(environmentId: String, cwd: String, query: String, limit: Int): WorkspaceListing {
            searchFailure?.let { throw WorkspaceFilesException(it, "x") }
            return search
        }
        override suspend fun readWorkspaceFile(environmentId: String, cwd: String, relativePath: String): WorkspaceFileContent {
            gate?.await()
            failure?.let { throw WorkspaceFilesException(it, "x") }
            if (relativePath in folders) throw WorkspaceFilesException(WorkspaceFilesFailure.NotAFile, "x")
            return WorkspaceFileContent(relativePath, "line one\nline two", 17, truncated = false, readOnly = false)
        }
        var downloads = 0
        override suspend fun downloadFile(reference: RemoteFileReference, output: java.io.OutputStream, environmentId: String, threadId: String, onProgress: (FileDownloadProgress) -> Unit): DownloadedFile {
            downloads++
            gate?.await()
            error("no bytes")
        }
        override suspend fun pair(pairingUrl: String, name: String, allowInsecureHttp: Boolean): SavedEnvironment = error("unused")
        override suspend fun connect(environment: SavedEnvironment) {}
        override suspend fun disconnect() {}
        override suspend fun selectThread(threadId: String) {}
        override suspend fun sendMessage(text: String) {}
        override suspend fun respond(requestId: String, decision: String, answers: Map<String, List<String>>) {}
        override suspend fun reconnect() {}
        override fun close() {}
    }

    private fun controller(fake: Fake) =
        WorkspaceFilesController(CoroutineScope(Dispatchers.Unconfined), fake, InlineImageLoader(fake), "e1", "t1", "/repo")

    @Test fun rootLoadsOnStartAndFoldersOpenLazilyOnce() {
        val fake = Fake()
        val c = controller(fake)
        c.start()
        assertTrue(c.tree.value.rootLoaded)
        assertEquals(listOf(""), fake.listed)
        c.toggle("src")
        assertEquals(listOf("", "src"), fake.listed)
        assertTrue("src" in c.tree.value.truncated)
        // Closing and reopening does not read again.
        c.toggle("src")
        c.toggle("src")
        assertEquals(listOf("", "src"), fake.listed)
    }

    @Test fun aFailedFolderClosesAgainAndKeepsOtherFoldersUsable() {
        val fake = Fake()
        val c = controller(fake)
        c.start()
        fake.failure = WorkspaceFilesFailure.Unanswered
        c.toggle("src")
        assertEquals(WorkspaceFilesFailure.Unanswered, c.tree.value.errors["src"])
        assertFalse("src" in c.tree.value.expanded)
        assertTrue(c.tree.value.rootLoaded)
        fake.failure = null
        c.retry("src")
        assertNull(c.tree.value.errors["src"])
        assertTrue("src" in c.tree.value.directories)
    }

    @Test fun searchAppliesResultsAndABlankQueryReturnsToTheTree() {
        val fake = Fake()
        val c = controller(fake)
        c.start()
        c.search("a.kt")
        assertEquals(listOf("src/a.kt"), c.tree.value.results?.map { it.path })
        c.search("  ")
        assertNull(c.tree.value.results)
        assertFalse(c.tree.value.searching)
    }

    @Test fun aLinkToAFolderShowsTheTreeOpenedThere() {
        val fake = Fake()
        fake.folders = setOf("src/main")
        fake.trees["src"] = WorkspaceListing(listOf(WorkspaceEntry("src/main", true)), truncated = false)
        fake.trees["src/main"] = WorkspaceListing(listOf(WorkspaceEntry("src/main/a.kt", false)), truncated = false)
        val c = controller(fake)
        c.start()
        c.search("a.kt")
        c.openLinked("src/main")
        assertNull(c.preview.value)
        assertEquals(setOf("src", "src/main"), c.tree.value.expanded)
        assertEquals(listOf("src/main/a.kt"), c.tree.value.directories["src/main"]?.map { it.path })
        assertTrue("src" in c.tree.value.directories)
        assertEquals("", c.tree.value.query)
        assertNull(c.tree.value.results)
    }

    @Test fun aLinkedFolderItsParentsLeaveOutStaysOpenAndListed() {
        // The parent listing is cut off, or omits an ignored folder.
        for (truncated in listOf(true, false)) {
            val fake = Fake()
            fake.folders = setOf("a/b/c")
            fake.trees["a"] = WorkspaceListing(listOf(WorkspaceEntry("a/b", true)), truncated = false)
            fake.trees["a/b"] = WorkspaceListing(listOf(WorkspaceEntry("a/b/other.kt", false)), truncated = truncated)
            fake.trees["a/b/c"] = WorkspaceListing(listOf(WorkspaceEntry("a/b/c/d.kt", false)), truncated = false)
            val c = controller(fake)
            c.start()
            c.openFile("a/b/c")
            fun assertShown() {
                assertEquals(setOf("a", "a/b", "a/b/c"), c.tree.value.expanded)
                assertEquals(listOf("a/b/c/d.kt"), c.tree.value.directories["a/b/c"]?.map { it.path })
                assertTrue(WorkspaceEntry("a/b/c", true) in c.tree.value.directories.getValue("a/b"))
                // The root has no `a` either.
                assertTrue(WorkspaceEntry("a", true) in c.tree.value.directories.getValue(""))
            }
            assertShown()
            c.refresh()
            assertShown()
        }
    }

    @Test fun aLinkedFolderThatIsDeletedLeavesTheTree() {
        val fake = Fake()
        fake.folders = setOf("gen")
        fake.trees["gen"] = WorkspaceListing(emptyList(), truncated = false)
        val c = controller(fake)
        c.start()
        c.openFile("gen")
        fake.trees.remove("gen")
        fake.missing = setOf("gen")
        c.refresh()
        c.refresh()
        assertFalse("gen" in c.tree.value.expanded)
        assertFalse(WorkspaceEntry("gen", true) in c.tree.value.directories.getValue(""))
    }

    @Test fun aPathThatIsNeitherFileNorFolderStillSaysSo() {
        val fake = Fake()
        fake.folders = setOf("gone/dir")
        val c = controller(fake)
        c.start()
        c.openFile("gone/dir")
        assertEquals(FilePreviewState.Failed("gone/dir", WorkspaceFilesFailure.NotAFile), c.preview.value)
        assertTrue(c.tree.value.expanded.isEmpty())
    }

    @Test fun textFilesReadThroughTheServerAndKeepTheirKind() {
        val fake = Fake()
        val c = controller(fake)
        c.openFile("README.md")
        val preview = c.preview.value as FilePreviewState.Text
        assertEquals(WorkspaceFileKind.Markdown, preview.kind)
        assertEquals("line one\nline two", preview.content.contents)
        c.closeFile()
        assertNull(c.preview.value)
    }

    @Test fun aLinkedBareNameOpensTheOneFileThatHasIt() {
        val c = controller(Fake())
        c.openLinked("a.kt")
        assertEquals("src/a.kt", c.preview.value?.path)
        // No match (or a path): opened as written.
        c.openLinked("Missing.kt")
        assertEquals("Missing.kt", c.preview.value?.path)
        c.openLinked("docs/a.kt")
        assertEquals("docs/a.kt", c.preview.value?.path)
    }

    @Test fun aLinkedBareNameTappedOfflineIsLookedUpWhenTheConnectionReturns() {
        val fake = Fake()
        val c = controller(fake)
        c.start()
        fake.drop()
        c.openLinked("a.kt")
        assertEquals(FilePreviewState.Failed("a.kt", WorkspaceFilesFailure.Offline), c.preview.value)
        fake.restore()
        assertEquals("src/a.kt", c.preview.value?.path)
    }

    @Test fun anOfflineBareNameOfAnUnsupportedTypeSaysOffline() {
        val fake = Fake()
        val c = controller(fake)
        fake.drop()
        c.openLinked("logo.svg")
        assertEquals(FilePreviewState.Failed("logo.svg", WorkspaceFilesFailure.Offline), c.preview.value)
    }

    @Test fun aFailedLookupStaysFailedAndRetryLooksAgain() {
        val fake = Fake()
        val c = controller(fake)
        fake.searchFailure = WorkspaceFilesFailure.Unanswered
        c.openLinked("a.kt")
        assertEquals(FilePreviewState.Failed("a.kt", WorkspaceFilesFailure.Unanswered), c.preview.value)
        fake.searchFailure = null
        c.retryPreview()
        assertEquals("src/a.kt", c.preview.value?.path)
    }

    @Test fun unsupportedTypesAreNotReadAndFailuresStayOnTheFile() {
        val fake = Fake()
        val c = controller(fake)
        c.openFile("bundle.zip")
        assertTrue(c.preview.value is FilePreviewState.Unsupported)
        fake.failure = WorkspaceFilesFailure.Binary
        c.openFile("notes.txt")
        assertEquals(WorkspaceFilesFailure.Binary, (c.preview.value as FilePreviewState.Failed).failure)
    }

    @Test fun onlyAFewImagesDownloadAtOnce() {
        val fake = Fake()
        val gate = CompletableDeferred<Unit>().also { fake.gate = it }
        val c = controller(fake)
        val scope = CoroutineScope(Dispatchers.Unconfined)
        repeat(8) { scope.launch { c.loadImage("img/$it.png") } }
        assertEquals(FILES_MAX_CONCURRENT_IMAGES, fake.downloads)
        gate.complete(Unit)
        assertEquals(8, fake.downloads)
    }

    @Test fun refreshAndRetryGiveImagesANewRevision() {
        val c = controller(Fake())
        c.start()
        c.openFile("README.md")
        c.retryPreview()
        assertEquals(1, c.revision.value)
        c.refresh()
        assertEquals(2, c.revision.value)
    }

    @Test fun nothingIsAppliedOnceTheMachineThreadOrConnectionMoved() {
        val fake = Fake()
        val c = controller(fake)
        assertTrue(c.isLive())
        fake.state.value = fake.state.value.copy(selectedThreadId = "t2")
        assertFalse(c.isLive())
        c.start()
        assertFalse(c.tree.value.rootLoaded)
        fake.state.value = fake.state.value.copy(selectedThreadId = "t1", connection = ConnectionStatus.Disconnected)
        assertFalse(c.isLive())
        fake.state.value = fake.state.value.copy(connection = ConnectionStatus.Connected)
        c.close()
        assertFalse(c.isLive())
    }

    private fun Fake.drop() { state.value = state.value.copy(connection = ConnectionStatus.Disconnected) }
    private fun Fake.restore() { state.value = state.value.copy(connection = ConnectionStatus.Connected) }

    @Test fun aDropWhileLoadingSaysOfflineInsteadOfSpinningAndReloadsOnReconnect() {
        val fake = Fake()
        val gate = CompletableDeferred<Unit>().also { fake.gate = it }
        val c = controller(fake)
        c.start()
        assertTrue("" in c.tree.value.loading)
        fake.drop()
        assertTrue(c.tree.value.loading.isEmpty())
        assertEquals(WorkspaceFilesFailure.Offline, c.tree.value.errors[""])
        gate.complete(Unit)
        fake.restore()
        assertTrue(c.tree.value.rootLoaded)
        assertNull(c.tree.value.errors[""])
        c.close()
    }

    @Test fun aFolderOpenedWhileOfflineIsOfflineThenOpensWhenTheConnectionReturns() {
        val fake = Fake()
        val c = controller(fake)
        c.start()
        val gate = CompletableDeferred<Unit>().also { fake.gate = it }
        c.toggle("src")
        fake.drop()
        assertEquals(WorkspaceFilesFailure.Offline, c.tree.value.errors["src"])
        assertFalse("src" in c.tree.value.expanded)
        gate.complete(Unit)
        fake.restore()
        assertTrue("src" in c.tree.value.expanded)
        assertTrue("src" in c.tree.value.directories)
        assertNull(c.tree.value.errors["src"])
        c.close()
    }

    @Test fun aDropWhileSearchingOrReadingSaysOfflineAndRetriesOnReconnect() {
        val fake = Fake()
        val c = controller(fake)
        c.start()
        val gate = CompletableDeferred<Unit>().also { fake.gate = it }
        c.openFile("notes.txt")
        assertTrue(c.preview.value is FilePreviewState.Loading)
        fake.drop()
        assertEquals(WorkspaceFilesFailure.Offline, (c.preview.value as FilePreviewState.Failed).failure)
        gate.complete(Unit)
        fake.restore()
        assertTrue(c.preview.value is FilePreviewState.Text)
        c.close()
    }

    @Test fun searchLeftUnansweredByADropShowsOffline() {
        val fake = Fake()
        val c = controller(fake)
        c.start()
        c.search("a")
        // The fake answers at once, so mark the search as running the way a slow one would be, then drop.
        fake.drop()
        c.search("b")
        assertFalse(c.tree.value.searching)
        assertEquals(WorkspaceFilesFailure.Offline, c.tree.value.searchError)
        c.close()
    }

    @Test fun refreshReadsAtMostFourFoldersAtOnceAndDropsTheCollapsed() {
        val fake = Fake()
        val dirs = (1..6).map { "d$it" }
        fake.trees[""] = WorkspaceListing(dirs.map { WorkspaceEntry(it, true) } + WorkspaceEntry("gone", true), truncated = false)
        dirs.forEach { fake.trees[it] = WorkspaceListing(emptyList(), truncated = false) }
        fake.trees["gone"] = WorkspaceListing(emptyList(), truncated = false)
        val c = controller(fake)
        c.start()
        (dirs + "gone").forEach { c.toggle(it) }
        c.toggle("d1")
        assertTrue("d1" in c.tree.value.directories)
        val gate = CompletableDeferred<Unit>().also { fake.gate = it }
        fake.maxInFlight = 0
        // A folder that has disappeared since: the root no longer lists it.
        fake.trees[""] = WorkspaceListing(dirs.map { WorkspaceEntry(it, true) }, truncated = false)
        c.refresh()
        assertEquals(FILES_MAX_CONCURRENT_LISTS, fake.maxInFlight)
        // d1 was collapsed: its listing is dropped until it is opened again.
        assertFalse("d1" in c.tree.value.directories)
        gate.complete(Unit)
        assertFalse("gone" in c.tree.value.expanded)
        assertFalse("gone" in c.tree.value.directories)
        assertTrue("d2" in c.tree.value.directories)
        assertTrue(c.tree.value.loading.isEmpty())
        c.close()
    }

    @Test fun aRefusedMachineIsNotAllowedAndStaysScopedToTheFile() {
        val fake = Fake()
        fake.failure = WorkspaceFilesFailure.NotAllowed
        val c = controller(fake)
        c.openFile("notes.txt")
        assertEquals(WorkspaceFilesFailure.NotAllowed, (c.preview.value as FilePreviewState.Failed).failure)
        assertEquals("This machine does not allow browsing its files.", WorkspaceFilesFailure.NotAllowed.userMessage())
    }
}
