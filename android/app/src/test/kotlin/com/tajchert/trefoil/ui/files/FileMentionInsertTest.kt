package com.tajchert.trefoil.ui.files

import com.tajchert.trefoil.core.model.ClientState
import com.tajchert.trefoil.core.model.Project
import com.tajchert.trefoil.core.model.ThreadSummary
import com.tajchert.trefoil.core.model.workspaceFileMention
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FileMentionInsertTest {
    @Test fun mentionGoesAfterTheWordsOnceWithATrailingSpace() {
        assertEquals("@\"src/a.kt\" ", addFileMention("", "@\"src/a.kt\"", 1000))
        assertEquals("look at @\"src/a.kt\" ", addFileMention("look at", "@\"src/a.kt\"", 1000))
        assertEquals("look at \n@\"src/a.kt\" ", addFileMention("look at \n", "@\"src/a.kt\"", 1000))
    }

    @Test fun aMentionAlreadyInTheDraftIsKept() {
        val once = addFileMention("fix", "@\"a.kt\"", 1000)!!
        assertEquals(once, addFileMention(once, "@\"a.kt\"", 1000))
        // A longer path that merely starts with the same characters is a different file.
        assertEquals("$once@\"a.kt.bak\" ", addFileMention(once, "@\"a.kt.bak\"", 1000))
    }

    @Test fun theBrowsersMentionIsQuotedAndSurvivesTrailingPunctuationRules() {
        val mention = workspaceFileMention("src/main/foo.kt")!!
        assertEquals("@\"src/main/foo.kt\"", mention)
        assertEquals("see @\"src/main/foo.kt\" ", addFileMention("see", mention, 1000))
    }

    @Test fun quotedMentionsAreTokensToo() {
        val once = addFileMention("", "@\"my docs/a b.md\"", 1000)!!
        assertEquals(once, addFileMention(once, "@\"my docs/a b.md\"", 1000))
    }

    @Test fun nothingIsAddedWhenItWouldNotFit() {
        assertNull(addFileMention("x".repeat(8), "@abcdef", 10))
        assertEquals("@abcdef ", addFileMention("", "@abcdef", 8))
    }

    @Test fun workspaceRootIsTheThreadsWorktreeElseItsProjectRoot() {
        val state = ClientState(projects = listOf(Project("p1", "App", "/repo")))
        val thread = ThreadSummary("t1", "p1", "Thread")
        assertEquals("/repo", threadWorkspaceCwd(state, thread))
        assertEquals("/work/tree", threadWorkspaceCwd(state, thread.copy(worktreePath = "/work/tree")))
        assertEquals("/repo", threadWorkspaceCwd(state, thread.copy(worktreePath = " ")))
        assertEquals("Spaces around a folder name are part of it", "/work/tree ", threadWorkspaceCwd(state, thread.copy(worktreePath = "/work/tree ")))
        assertNull(threadWorkspaceCwd(state, thread.copy(projectId = "other")))
        assertNull(threadWorkspaceCwd(ClientState(projects = listOf(Project("p1", "App", ""))), thread))
    }
}
