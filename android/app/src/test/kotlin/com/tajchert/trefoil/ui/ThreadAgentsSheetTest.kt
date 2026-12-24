package com.tajchert.trefoil.ui

import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.unit.Density
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.tajchert.trefoil.core.model.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ThreadAgentsSheetTest {
    @get:Rule val compose = createComposeRule()
    private val running = AgentRowUi("a", "Explore code", "Working", SubagentTone.Working, elapsed = "5s", modelLine = "Claude · Sonnet", detail = "Reading files", openThreadId = "child", canStop = true)
    private val remote = AgentRowUi("b", "Remote task", "Failed", SubagentTone.Failed, detail = "Boom", runsOn = "Studio")

    @Test fun emptyState() {
        compose.setContent { MaterialTheme { ThreadAgentsSheetContent(emptyList(), {}, {}) } }
        compose.onNodeWithText("Agents").assertIsDisplayed()
        compose.onNodeWithText("No agents in this turn.").assertIsDisplayed()
    }

    @Test fun rowsRenderAndOpenability() {
        var opened: String? = null
        compose.setContent { MaterialTheme { ThreadAgentsSheetContent(listOf(running, remote), { opened = it }, {}) } }
        compose.onNodeWithText("Explore code").assertIsDisplayed()
        compose.onNodeWithText("· Working").assertIsDisplayed()
        compose.onNodeWithText("Claude · Sonnet").assertIsDisplayed()
        compose.onNodeWithText("Reading files").assertIsDisplayed()
        compose.onNodeWithText("Boom").assertIsDisplayed()
        compose.onNodeWithText("on Studio").assertIsDisplayed()
        compose.onNodeWithTag("agent-row-b").assertHasNoClickAction()
        compose.onNodeWithTag("agent-row-a").performClick()
        assertEquals("child", opened)
    }

    @Test fun stopNeedsConfirmation() {
        var stopped: String? = null
        compose.setContent { MaterialTheme { ThreadAgentsSheetContent(listOf(running), {}, { stopped = it }) } }
        compose.onNodeWithContentDescription("Stop Explore code").performClick()
        compose.onNodeWithText("Stop agent?").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        assertNull(stopped)
        compose.onNodeWithContentDescription("Stop Explore code").performClick()
        compose.onNodeWithText("Stop").performClick()
        assertEquals("a", stopped)
    }

    @Test fun rowsWithoutCanStopHaveNoStopButton() {
        compose.setContent { MaterialTheme { ThreadAgentsSheetContent(listOf(running.copy(canStop = false)), {}, {}) } }
        compose.onNodeWithContentDescription("Stop Explore code").assertDoesNotExist()
    }

    @Test fun agentsMenuItemVisibleOnlyWithRoster() {
        val env = SavedEnvironment("env", "Fixture", "https://example.test", "fixture")
        val state = ClientState(environment = env)
        var opened = false
        compose.setContent { MaterialTheme { ThreadActionsMenu(state, ThreadSummary("t", "p", "T"), onOpenAgents = { opened = true }) { _, _, _ -> } } }
        compose.onNodeWithContentDescription("Thread actions for T").performClick()
        compose.onNodeWithText("Agents").performClick()
        assertTrue(opened)
    }

    @Test fun agentsMenuItemHiddenWithoutRoster() {
        val env = SavedEnvironment("env", "Fixture", "https://example.test", "fixture")
        compose.setContent { MaterialTheme { ThreadActionsMenu(ClientState(environment = env), ThreadSummary("t", "p", "T")) { _, _, _ -> } } }
        compose.onNodeWithContentDescription("Thread actions for T").performClick()
        compose.onNodeWithText("Agents").assertDoesNotExist()
    }

    @Test fun providerNativeChildShowsReadOnlyBar() {
        val child = ThreadSummary("c", "p", "Child", parentThreadId = "parent", relationshipToParent = "subagent", creationSource = "provider", model = "sonnet")
        var parent = false
        compose.setContent { MaterialTheme { ReadOnlySubagentBar(child, 0L) { parent = true } } }
        compose.onNodeWithText("sonnet").assertIsDisplayed()
        compose.onNodeWithText("Runs on its own", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Open parent").performClick()
        assertTrue(parent)
    }

    @Test fun readOnlyBarPutsOpenParentBelowTheTextAtLargeFont() {
        val child = ThreadSummary("c", "p", "Child", parentThreadId = "parent", relationshipToParent = "subagent", creationSource = "provider", model = "sonnet")
        var fontScale by mutableStateOf(1f)
        compose.setContent {
            val density = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density, fontScale)) { MaterialTheme { ReadOnlySubagentBar(child, 0L) {} } }
        }
        fun bounds(text: String) = compose.onNodeWithText(text, substring = true).getUnclippedBoundsInRoot()
        assertTrue(bounds("Open parent").left > bounds("Runs on its own").right)
        fontScale = 1.3f
        assertTrue(bounds("Open parent").top >= bounds("Runs on its own").bottom)
    }

    @Test fun conversationReplacesComposerForProviderNativeChild() {
        val env = SavedEnvironment("env", "Fixture", "https://example.test", "fixture")
        val child = ThreadSummary("c", "p", "Child", parentThreadId = "parent", relationshipToParent = "subagent", creationSource = "provider")
        val state = ClientState(environment = env, selectedThreadId = "c", threads = listOf(child), projects = listOf(Project("p", "P")))
        compose.setContent { MaterialTheme { Conversation(state, {}, {}, { _, _, _ -> }, onOpenParent = {}) } }
        compose.onNodeWithTag("readonly-subagent-bar").assertIsDisplayed()
        compose.onNodeWithText("Reply…").assertDoesNotExist()
    }

    @Test fun agentRowsMapRosterAndGateStopOnCanWrite() {
        val live = Subagent(id = "s1", threadId = "parent", runId = "r1", origin = "app_owned", driver = "codex", childThreadId = "child", title = "Explore", status = "running", progress = "Reading")
        val roster = subagentRoster(listOf(ConversationRun("r1", "running", startedAt = "2026-01-01T00:00:00Z")), listOf(live))!!
        val on = agentRows(roster, emptyList(), emptyList(), 0L, canWrite = true).single()
        assertEquals("Explore", on.title)
        assertEquals("child", on.openThreadId)
        assertEquals(live.canStop, on.canStop)
        assertFalse(agentRows(roster, emptyList(), emptyList(), 0L, canWrite = false).single().canStop)
    }

    @Test fun agentRowsKeepOneRowPerIdSoTheLazyListKeysStayUnique() {
        fun agent(title: String) = Subagent(id = "same", threadId = "parent", runId = "r1", origin = "app_owned", driver = "codex", childThreadId = "child-$title", title = title, status = "running")
        val roster = subagentRoster(listOf(ConversationRun("r1", "running", startedAt = "2026-01-01T00:00:00Z")), listOf(agent("First"), agent("Second")))!!
        assertEquals(listOf("First"), agentRows(roster, emptyList(), emptyList(), 0L, canWrite = true).map { it.title })
    }
}
