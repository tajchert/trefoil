@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.tajchert.trefoil.ui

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
class ThreadActionsUiTest {
    @get:Rule val compose = createComposeRule()
    private val environment = SavedEnvironment("env", "Fixture", "https://example.test", "fixture")
    @Test fun settleFromHeaderLeavesOnlySinglePaneConversation() {
        assertTrue(settleLeavesConversation(ThreadAction.Settle, twoPane = false))
        assertFalse(settleLeavesConversation(ThreadAction.Settle, twoPane = true))
        ThreadAction.entries.filter { it != ThreadAction.Settle }.forEach { assertFalse(settleLeavesConversation(it, twoPane = false)) }
    }
    @Test fun rowMenuMutatesItsOwnTargetWithoutSelectingIt() {
        var selected: String? = null
        var action: Pair<ThreadTarget, ThreadAction>? = null
        val row = ThreadSummary("row", "p", "Row")
        val state = ClientState(environment = environment, connection = ConnectionStatus.Connected, canWriteThreads = true, threadActionsConfigured = true,
            selectedThreadId = "different", projects = listOf(Project("p", "P")), threads = listOf(row))
        compose.setContent { MaterialTheme { ThreadList(state, { selected = it }, {}, { target, operation, _ -> action = target to operation }) } }
        compose.onNodeWithText("Row").performMouseInput { rightClick() }
        compose.onNodeWithText("Settle").performClick()
        assertEquals(ThreadTarget("env", "row") to ThreadAction.Settle, action)
        assertNull(selected)
    }
    @Test fun rowMenuIsReachableAsAnAccessibilityAction() {
        var action: ThreadAction? = null
        val state = ClientState(environment = environment, connection = ConnectionStatus.Connected, canWriteThreads = true, threadActionsConfigured = true,
            projects = listOf(Project("p", "P")), threads = listOf(ThreadSummary("row", "p", "Row")))
        compose.setContent { MaterialTheme { ThreadList(state, {}, {}, { _, operation, _ -> action = operation }) } }
        val row = compose.onNode(hasText("Row") and hasClickAction())
        val custom = row.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.CustomActions]
        assertEquals(listOf("Thread actions for Row", "Select Row"), custom.map { it.label })
        compose.runOnUiThread { custom.first().action() }
        compose.onNodeWithText("Pin").performClick()
        assertEquals(ThreadAction.Pin, action)
    }
    /** The list with one row whose dialog [open] opened, and a way to change that row. */
    private fun listWithDialog(open: String, actions: MutableList<Triple<ThreadTarget, ThreadAction, String?>> = mutableListOf()): (ThreadSummary) -> Unit {
        val base = ClientState(environment = environment, connection = ConnectionStatus.Connected, canWriteThreads = true, threadActionsConfigured = true,
            projects = listOf(Project("p", "P")), threads = listOf(ThreadSummary("row", "p", "Row", "completed"), ThreadSummary("other", "p", "Other", "completed")))
        val state = androidx.compose.runtime.mutableStateOf(base)
        compose.setContent { MaterialTheme { ThreadList(state.value, {}, {}, { target, action, value -> actions += Triple(target, action, value) }) } }
        compose.onNodeWithText("Row").performMouseInput { rightClick() }
        compose.onNodeWithText(open).performClick()
        return { row -> state.value = base.copy(threads = listOf(row, base.threads[1])); compose.waitForIdle() }
    }
    @Test fun renamingSurvivesTheRowChangingSectionAndTitle() {
        val actions = mutableListOf<Triple<ThreadTarget, ThreadAction, String?>>()
        val change = listWithDialog("Rename", actions)
        compose.onNode(hasSetTextAction()).performTextReplacement("Typed by hand")
        change(ThreadSummary("row", "p", "Row", "running", activityRunStatus = "running"))
        change(ThreadSummary("row", "p", "Named by the server", "completed", settledOverride = "settled"))
        compose.onNode(hasSetTextAction()).assertTextContains("Typed by hand")
        compose.onNodeWithText("Save").performClick()
        assertEquals(listOf(Triple(ThreadTarget("env", "row"), ThreadAction.Rename, "Typed by hand")), actions)
        compose.onNodeWithText("Rename thread").assertDoesNotExist()
    }
    @Test fun snoozingSurvivesTheRowChangingSectionAndEndsWithTheThread() {
        val change = listWithDialog("Snooze…")
        change(ThreadSummary("row", "p", "Row", "completed", pendingRequestKind = "approval"))
        compose.onNodeWithText("Snooze thread").assertExists()
        change(ThreadSummary("row", "p", "Row", "completed", archivedAt = "2026-12-01T00:00:00Z"))
        compose.onNodeWithText("Snooze thread").assertDoesNotExist()
        change(ThreadSummary("row", "p", "Row", "completed"))
        compose.onNodeWithText("Snooze thread").assertDoesNotExist()
    }
    @Test fun disconnectedMenuKeepsCopyAvailableAndDisablesMutations() {
        compose.setContent { MaterialTheme { ThreadActionsMenu(ClientState(environment = environment), ThreadSummary("row", "p", "Row")) { _, _, _ -> fail() } } }
        compose.onNodeWithContentDescription("Thread actions for Row").performClick()
        listOf("Settle", "Pin", "Rename", "Snooze…").forEach { compose.onNodeWithText(it).assertIsNotEnabled() }
        compose.onNodeWithText("Copy thread").assertIsEnabled()
        compose.onNodeWithText("Copy thread ID").assertIsEnabled()
    }
    @Test fun wideSelectionAndReferenceAreEnvironmentScoped() {
        assertTrue(selectedThreadActionsVisible(true, false, null, "row"))
        assertFalse(selectedThreadActionsVisible(false, false, null, "row"))
        assertEquals("https://app.t3.codes/threads/env%20a/row%2F1", threadCopyReference(ThreadTarget("env a", "row/1")))
    }
    @Test fun snoozePresetsArePresented() {
        val state = ClientState(environment = environment, connection = ConnectionStatus.Connected, canWriteThreads = true, threadActionsConfigured = true)
        compose.setContent { MaterialTheme { ThreadActionsMenu(state, ThreadSummary("row", "p", "Row")) { _, _, _ -> } } }
        compose.onNodeWithContentDescription("Thread actions for Row").performClick()
        compose.onNodeWithText("Snooze…").performClick()
        listOf("For one hour", "Tomorrow at 9 AM", "In one week", "Indefinitely", "Custom date and time…").forEach { compose.onNodeWithText(it).assertExists() }
    }
    @Test fun missingServerConfigurationDisablesPinAndSnooze() {
        compose.setContent { MaterialTheme { ThreadActionsMenu(ClientState(environment = environment, connection = ConnectionStatus.Connected, canWriteThreads = true), ThreadSummary("row", "p", "Row")) { _, _, _ -> } } }
        compose.onNodeWithContentDescription("Thread actions for Row").performClick()
        compose.onNodeWithText("Settle").assertIsEnabled()
        compose.onNodeWithText("Pin").assertIsNotEnabled()
        compose.onNodeWithText("Snooze…").assertIsNotEnabled()
    }
    @Test fun projectFilterNarrowsList() {
        val state = ClientState(environment = environment, projects = listOf(Project("a", "Alpha"), Project("b", "Beta")),
            threads = listOf(ThreadSummary("a", "a", "First"), ThreadSummary("b", "b", "Second")))
        compose.setContent { MaterialTheme { ThreadList(state, {}, {}) } }
        compose.onNodeWithText("Project").performClick()
        compose.onNode(hasText("Alpha") and hasAnyAncestor(isPopup())).performClick()
        compose.onNodeWithText("First").assertExists()
        compose.onNodeWithText("Second").assertDoesNotExist()
    }
}
