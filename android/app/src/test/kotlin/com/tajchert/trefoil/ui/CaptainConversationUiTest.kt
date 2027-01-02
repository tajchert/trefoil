package com.tajchert.trefoil.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.tajchert.trefoil.core.model.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class CaptainConversationUiTest {
    @get:Rule val compose = createComposeRule()

    private val captain = ThreadCaptain("2026-01-01T10:00:00Z", "Reviewing two threads")
    private val runs = listOf(ConversationRun("r", "completed", startedAt = "2026-01-01T10:01:00Z", completedAt = "2026-01-01T10:05:00Z"))
    private val messages = listOf(
        ConversationMessage("u", "user", "Ship it", createdAt = "2026-01-01T10:01:00Z", createdBy = "user", runId = "r", ordinal = 1),
        ConversationMessage("a", "assistant", "Internal note", createdAt = "2026-01-01T10:04:00Z", runId = "r", ordinal = 4),
    )
    private val activities = listOf(
        ToolActivity("c", "Ran", kind = "command_execution", status = "completed", startedAt = "2026-01-01T10:02:00Z", runId = "r", ordinal = 2),
        ToolActivity("s", "message_user", kind = "dynamic_tool", status = "completed", startedAt = "2026-01-01T10:03:00Z", runId = "r", ordinal = 3, sentMessage = "Shipped"),
    )
    private fun state(role: ThreadCaptain?, activeRunId: String? = null, activityRunStatus: String? = null) = ClientState(
        connection = ConnectionStatus.Connected, canRead = true, projects = listOf(Project("p", "app")), selectedThreadId = "t", activeRunId = activeRunId,
        threads = listOf(ThreadSummary("t", "p", "Captain", captain = role, activityRunStatus = activityRunStatus)), messages = messages, activities = activities, runs = runs,
    )

    @Test fun hiddenRowsLeaveNoWorkRowBehind() {
        assertTrue(foldedConversation(messages, activities, null, runs, false).any { it is ConversationEntry.Work })
        assertEquals(listOf("message:u", "sent-message:s"), foldedConversation(messages, activities, null, runs, false, captain).map { it.key })
    }

    @Test fun oneStatusLineStandsForTheHiddenWork() {
        assertNull("Other threads keep their own live rows", captainLiveTurn(state(null, "r"), null, false))
        assertEquals(LiveTurnLayout(null, emptyList(), "Reviewing two threads", working = true), captainLiveTurn(state(captain, "r"), captain, false))
        val request = listOf(RuntimeRequest("q", "user_input", "Which one?"))
        assertEquals(LiveTurnLayout(null, emptyList(), "Reviewing two threads", working = false), captainLiveTurn(state(captain).copy(requests = request), captain, false))
        assertNull("An idle captain's status is from its last turn", captainLiveTurn(state(captain), captain, false)!!.thinkingLabel)
        assertNull(captainLiveTurn(state(captain, "r"), captain, turnEnded = true)!!.thinkingLabel)
        val quiet = captain.copy(status = null)
        assertEquals("Working", captainLiveTurn(state(quiet, "r"), quiet, false)!!.thinkingLabel)
        assertEquals("Working", captainLiveTurn(state(quiet, activityRunStatus = "running"), quiet, false)!!.thinkingLabel)
        assertNull(captainLiveTurn(state(quiet, "r"), quiet, turnEnded = true)!!.thinkingLabel)
        val asking = state(quiet, "r").copy(requests = request)
        assertNull("The question says it", captainLiveTurn(asking, quiet, false)!!.thinkingLabel)
    }

    private fun hidden(page: Int) = List(5) { ConversationMessage("h$page-$it", "assistant", "Hidden", createdAt = "2026-01-01T10:02:00Z", ordinal = -page * 10 + it) }
    private val cursorsAsked = mutableListOf<Int>()

    /** A thread of [pages] older pages, each answered at once with [page]. */
    private fun showPaged(role: ThreadCaptain?, pages: Int, page: (Int) -> ClientState.() -> ClientState) {
        var shown by mutableStateOf(state(role, "r").copy(messages = if (role == null) emptyList() else hidden(0), activities = emptyList()))
        var history by mutableStateOf(ThreadHistoryState(threadId = "t", supported = true, hasMore = true, cursorKey = 1))
        compose.setContent { TrefoilTheme { Box(Modifier.size(390.dp, 844.dp)) { Conversation(shown, send = {}, interrupt = {}, respond = { _, _, _ -> }, history = history, onLoadEarlierHistory = {
            cursorsAsked += history.cursorKey
            shown = page(cursorsAsked.size)(shown)
            history = history.copy(cursorKey = history.cursorKey + 1, hasMore = cursorsAsked.size < pages)
        }) } } }
        compose.waitForIdle()
    }

    /**
     * A page can hold only hidden rows: the list does not change, so nothing but the new cursor asks for the next one. The
     * history here goes on for 30 pages, so only the limit ends the loading.
     */
    @Test fun olderPagesKeepLoadingWhileTheyAddNoVisibleRow() {
        showPaged(captain, pages = 30) { page -> {
            copy(messages = (if (page == 4) listOf(ConversationMessage("old", "user", "Before the promotion", createdAt = "2026-01-01T09:00:00Z", ordinal = -page * 10)) else hidden(page)) + messages)
        } }
        assertEquals("three hidden pages, one with a row, then five hidden ones", (1..9).toList(), cursorsAsked)
        compose.onNodeWithText("Before the promotion").assertIsDisplayed()
        compose.onNodeWithText("Reviewing two threads").assertIsDisplayed()
        compose.onNodeWithText("Nothing here yet").assertDoesNotExist()
        compose.onNodeWithTag(LOAD_HISTORY_KEY).assertIsDisplayed().performClick()
        compose.waitForIdle()
        assertEquals("a tap starts the count over", (1..14).toList(), cursorsAsked)
    }

    @Test fun otherThreadsLoadPagesWithoutALimit() {
        showPaged(null, pages = 8) { page -> { copy(activities = listOf(ToolActivity("k$page", "Checkpoint", kind = "checkpoint", ordinal = -page)) + activities) } }
        assertEquals((1..8).toList(), cursorsAsked)
    }
}
