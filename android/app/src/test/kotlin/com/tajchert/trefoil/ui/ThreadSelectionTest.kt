package com.tajchert.trefoil.ui

import android.content.Context
import android.content.DialogInterface
import android.os.Looper
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.session.ThreadWrite
import com.tajchert.trefoil.core.session.ThreadWriteFailure
import com.tajchert.trefoil.core.session.ThreadWriteOutcome
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ThreadSelectionTest {
    @get:Rule val compose = createComposeRule()
    private val environment = SavedEnvironment("env", "Fixture", "https://example.test", "fixture")
    private val launch = ThreadGroup("g1", "Launch")
    private val rows = listOf(
        ThreadSummary("one", "p", "First thread"),
        ThreadSummary("two", "p", "Second thread", group = launch),
    )
    private val state = ClientState(
        environment = environment, connection = ConnectionStatus.Connected, canWriteThreads = true, threadActionsConfigured = true,
        threadGroupsSupported = true, threadGroupsEnabled = true, projects = listOf(Project("p", "P")), threads = rows,
    )
    private val writes = mutableListOf<List<ThreadWrite>>()

    private fun show(state: ClientState = this.state, swipes: SwipeActions = SwipeActions(), onAction: (ThreadTarget, ThreadAction, String?) -> Unit = { _, _, _ -> }) {
        compose.setContent { MaterialTheme { ThreadList(state, {}, {}, onAction, swipes = swipes, onWrite = { writes += it }) } }
    }
    private fun target(id: String) = ThreadTarget("env", id)

    @Test fun bulkButtonsActOnlyOnTheThreadsTheyApplyTo() {
        val selection = bulkSelection(listOf(
            ThreadSummary("open", "p", "Open"),
            ThreadSummary("settled", "p", "Settled", settledOverride = "settled"),
            ThreadSummary("asleep", "p", "Asleep", snoozedUntil = "2099-01-01T00:00:00Z"),
            ThreadSummary("archived", "p", "Archived", archived = true),
        ), Instant.parse("2026-11-10T12:00:00Z"))
        assertEquals(4, selection.count)
        assertEquals(listOf("open", "asleep"), selection.settle.map { it.id })
        assertEquals(listOf("settled"), selection.unsettle.map { it.id })
        assertEquals(listOf("asleep"), selection.wake.map { it.id })
        assertFalse(selection.snooze.any { it.id == "asleep" || it.id == "archived" })
        assertFalse(selection.unsettles)
        assertFalse(selection.wakes)
    }

    @Test fun theReportNamesEachThreadUnderItsOutcome() {
        assertNull(threadWriteReport(emptyList()) { it })
        val report = threadWriteReport(listOf(
            ThreadWriteFailure(target("two"), ThreadWriteOutcome.NotSent),
            ThreadWriteFailure(target("one"), ThreadWriteOutcome.Failed),
        )) { if (it == "one") "First thread" else null }
        assertEquals("Not changed:\n• First thread\n\nNot sent, the connection ended:\n• Untitled conversation", report)
    }

    @Test fun swipeChoicesSurviveARestartAndUnknownValuesFallBackToNone() {
        val prefs = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences("swipe-test", Context.MODE_PRIVATE)
        assertEquals(SwipeActions(), loadSwipeActions(prefs))
        saveSwipeActions(prefs, SwipeActions(SwipeAction.Settle, SwipeAction.Snooze))
        assertEquals(SwipeActions(SwipeAction.Settle, SwipeAction.Snooze), loadSwipeActions(prefs))
        prefs.edit().putString("threadSwipeRight", "gone").commit()
        assertEquals(SwipeActions(left = SwipeAction.Snooze), loadSwipeActions(prefs))
    }

    @Test fun longPressSelectsAndSettleSendsOneCommandPerThread() {
        show()
        compose.onNodeWithText("First thread").performTouchInput { longClick() }
        compose.onNodeWithText("1 selected").assertExists()
        compose.onNodeWithText("Second thread").performClick()
        compose.onNodeWithText("2 selected").assertExists()
        compose.onNodeWithText("Settle (2)").performClick()
        assertEquals(listOf(listOf(
            ThreadWrite.Action(target("one"), ThreadAction.Settle),
            ThreadWrite.Action(target("two"), ThreadAction.Settle),
        )), writes.map { list -> list.sortedBy { it.target.threadId } })
        compose.onNodeWithText("2 selected").assertDoesNotExist()
    }

    @Test fun bulkSnoozeUsesTheSameChoicesAsASingleThread() {
        show()
        compose.onNodeWithText("First thread").performTouchInput { longClick() }
        compose.onNodeWithText("Select all").performClick()
        compose.onNodeWithText("Snooze… (2)").performClick()
        compose.onNodeWithText("Indefinitely").performClick()
        val sent = writes.single().map { it as ThreadWrite.Action }
        assertEquals(setOf(target("one"), target("two")), sent.map { it.target }.toSet())
        assertEquals(List(2) { ThreadAction.Snooze }, sent.map { it.action })
    }

    /** Picks a custom snooze for every thread, runs [meanwhile] while the time picker is open, then confirms it. */
    private fun customSnooze(meanwhile: (ClientState) -> ClientState) {
        var current by mutableStateOf(state)
        compose.setContent { MaterialTheme { ThreadList(current, {}, {}, onWrite = { writes += it }) } }
        fun confirm() {
            (ShadowDialog.getLatestDialog() as android.app.AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
        }
        compose.onNodeWithText("First thread").performTouchInput { longClick() }
        compose.onNodeWithText("Select all").performClick()
        compose.onNodeWithText("Snooze… (2)").performClick()
        compose.onNodeWithText("Custom date and time…").performClick()
        compose.waitForIdle()
        confirm() // the date
        current = meanwhile(state)
        compose.waitForIdle()
        confirm() // the time
    }

    @Test fun aCustomSnoozeSkipsAThreadThatLeftWhileThePickerWasOpen() {
        customSnooze { it.copy(threads = rows.filter { row -> row.id == "two" }) }
        assertEquals(listOf(target("two")), writes.single().map { it.target })
    }

    @Test fun aCustomSnoozeSendsNothingAfterTheMachineChanged() {
        customSnooze { it.copy(environment = environment.copy(id = "other")) }
        assertTrue(writes.isEmpty())
    }

    @Test fun bulkWritesAreDisabledWhileDisconnected() {
        show(state.copy(connection = ConnectionStatus.Disconnected))
        compose.onNodeWithText("First thread").performTouchInput { longClick() }
        compose.onNodeWithText("Settle (1)").assertIsNotEnabled()
        compose.onNodeWithText("Snooze… (1)").assertIsNotEnabled()
    }

    @Test fun addingToAnExistingGroupByNameJoinsIt() {
        show()
        compose.onNodeWithText("First thread").performTouchInput { longClick() }
        compose.onNodeWithContentDescription("More selection actions").performClick()
        compose.onNodeWithText("Add to group…").performClick()
        compose.onNode(hasText("Launch") and hasAnyAncestor(isDialog())).performClick()
        assertEquals(listOf(listOf(ThreadWrite.Group(target("one"), launch, null))), writes)
    }

    @Test fun tappingTheSecondOfTwoSameNamedGroupsJoinsThatOne() {
        val other = ThreadGroup("g2", "Launch")
        show(state.copy(threads = rows + ThreadSummary("three", "p", "Third thread", group = other)))
        compose.onNodeWithText("First thread").performTouchInput { longClick() }
        compose.onNodeWithContentDescription("More selection actions").performClick()
        compose.onNodeWithText("Add to group…").performClick()
        compose.onAllNodes(hasText("Launch") and hasClickAction() and hasAnyAncestor(isDialog()))[1].performClick()
        assertEquals(listOf(listOf(ThreadWrite.Group(target("one"), other, null))), writes)
    }

    @Test fun aDialogOpenedOnOneMachineClosesWhenTheMachineChanges() {
        var current by mutableStateOf(state)
        compose.setContent { MaterialTheme { ThreadList(current, {}, {}, onWrite = { writes += it }) } }
        compose.onNodeWithContentDescription("Group actions for Launch").performClick()
        compose.onNodeWithText("Ungroup").performClick()
        compose.onNode(isDialog()).assertExists()
        current = state.copy(environment = environment.copy(id = "other"))
        compose.onNode(isDialog()).assertDoesNotExist()
        assertTrue(writes.isEmpty())
    }

    @Test fun aGroupHeadingRenamesAndUngroupsItsMembers() {
        show()
        compose.onNodeWithContentDescription("Group actions for Launch").performClick()
        compose.onNodeWithText("Ungroup").performClick()
        compose.onNode(hasText("Ungroup") and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        assertEquals(listOf(listOf(ThreadWrite.Group(target("two"), null, launch))), writes)
    }

    @Test fun groupEditingIsHiddenWhenTheServerHasGroupsOff() {
        show(state.copy(threadGroupsEnabled = false))
        compose.onNodeWithContentDescription("Group actions for Launch").assertDoesNotExist()
        compose.onNodeWithText("First thread").performTouchInput { longClick() }
        compose.onNodeWithContentDescription("More selection actions").performClick()
        compose.onNodeWithText("Add to group…").assertDoesNotExist()
    }

    @Test fun swipingRunsTheChosenActionOnceAndTheOtherDirectionDoesNothing() {
        val actions = mutableListOf<Pair<ThreadTarget, ThreadAction>>()
        show(swipes = SwipeActions(right = SwipeAction.Settle), onAction = { target, action, _ -> actions += target to action })
        compose.onNodeWithText("First thread").performTouchInput { swipeLeft() }
        compose.waitForIdle()
        assertTrue(actions.isEmpty())
        compose.onNodeWithText("First thread").performTouchInput { swipeRight(startX = left, endX = width * 4f) }
        compose.waitForIdle()
        assertEquals(listOf(target("one") to ThreadAction.Settle), actions)
    }
}
