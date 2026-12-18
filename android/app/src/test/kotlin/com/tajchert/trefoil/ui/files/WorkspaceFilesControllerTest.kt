package com.tajchert.trefoil.ui.files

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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fixture data only: fake paths and contents, never a real workspace. Unconfined, so every fake answer lands before the call returns. */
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
        var search = WorkspaceListing(listOf(WorkspaceEntry("src/a.kt", false)), truncated = false)
        override suspend fun listWorkspaceEntries(environmentId: String, cwd: String, directoryPath: String): WorkspaceListing {
            listed += directoryPath
            failure?.let { throw WorkspaceFilesException(it, "x") }
            return trees.getValue(directoryPath)
        }
        override suspend fun searchWorkspaceEntries(environmentId: String, cwd: String, query: String, limit: Int): WorkspaceListing = search
        override suspend fun readWorkspaceFile(environmentId: String, cwd: String, relativePath: String): WorkspaceFileContent {
            failure?.let { throw WorkspaceFilesException(it, "x") }
            return WorkspaceFileContent(relativePath, "line one\nline two", 17, truncated = false, readOnly = false)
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

    @Test fun unsupportedTypesAreNotReadAndFailuresStayOnTheFile() {
        val fake = Fake()
        val c = controller(fake)
        c.openFile("bundle.zip")
        assertTrue(c.preview.value is FilePreviewState.Unsupported)
        fake.failure = WorkspaceFilesFailure.Binary
        c.openFile("notes.txt")
        assertEquals(WorkspaceFilesFailure.Binary, (c.preview.value as FilePreviewState.Failed).failure)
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
}
