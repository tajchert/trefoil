package com.tajchert.trefoil.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.tajchert.trefoil.core.model.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp")
class MessageSearchListTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val state = ClientState(
        environment = SavedEnvironment("env", "Workstation", "https://e.test", "t"), connection = ConnectionStatus.Connected, shellLoaded = true, shellLive = true, canWrite = true, canWriteThreads = true, threadActionsConfigured = true,
        projects = listOf(Project("trefoil", "Trefoil")),
        threads = listOf(ThreadSummary("title", "trefoil", "Deploy notes"), ThreadSummary("message", "trefoil", "Something else", latestMessage = "Last line")),
    )
    private val rules = MessageSearchRules(searchable = { it.length >= 3 }, ranges = { _, _ -> emptyList() }, find = { _, query -> PendingThreadFind(query) })
    private val opened = mutableListOf<String>()

    private fun list(search: suspend (String, String, String?) -> MessageSearchResult) {
        val ui = ThreadSearchUi(searchMessages = search, openAt = { id, find -> opened += "openAt:$id:${find.query}" })
        compose.setContent {
            TrefoilTheme {
                CompositionLocalProvider(LocalThreadSearch provides ui) {
                    ThreadList(state, select = { opened += "select:$it" }, create = {}, initialQuery = "deploy", searchRules = rules)
                }
            }
        }
    }

    private fun match(id: String) = MessageSearchMatch(id, "trefoil", MessageSearchSource.Assistant, "then deploy it")

    @Test fun messageMatchShowsItsExcerptAndOpensAtTheMessage() {
        list { _, _, _ -> MessageSearchResult(listOf(match("message"), match("title"))) }
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Agent: then deploy it").fetchSemanticsNodes().size == 1 }
        compose.onNodeWithText("Last line").assertDoesNotExist()
        compose.onNodeWithText("Something else").performClick()
        compose.onNodeWithText("Deploy notes").performClick()
        assertEquals(listOf("openAt:message:deploy", "select:message", "select:title"), opened)
    }

    @Test fun aWriteToAnUnheldRowSearchesAgain() {
        var asked = 0
        list { _, _, _ -> asked++; MessageSearchResult(emptyList(), listOf(ThreadSummary("old", "trefoil", "Archive of deployments", settledOverride = "settled"))) }
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Archive of deployments").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Archive of deployments").performTouchInput { longClick() }
        compose.onNodeWithText("Un-settle (1)").performClick()
        compose.waitUntil(5_000) { asked == 2 }
    }

    @Test fun failureShowsOnlyWhenNothingElseIsListed() {
        list { _, _, _ -> throw ThreadSearchException(ThreadSearchFailure.Failed, "Search failed") }
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        compose.onNodeWithText("Deploy notes").assertExists()
        compose.onNodeWithText("Search failed").assertDoesNotExist()
    }
}
