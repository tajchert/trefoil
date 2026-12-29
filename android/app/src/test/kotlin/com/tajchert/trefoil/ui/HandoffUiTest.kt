package com.tajchert.trefoil.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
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
class HandoffUiTest {
    @get:Rule val compose = createComposeRule()

    private fun state(handoff: ThreadHandoff?, messages: List<ConversationMessage> = listOf(ConversationMessage("m", "user", "Hello")), activities: List<ToolActivity> = emptyList()) =
        ClientState(selectedThreadId = "t", canWrite = true, connection = ConnectionStatus.Connected, messages = messages, activities = activities,
            threads = listOf(ThreadSummary("t", "p", "T", handoff = handoff)))

    @Test fun handoffRequestIsStandaloneAndNeverGroupedWithWork() {
        val work = ToolActivity("a", "Read", kind = "command_execution", runId = "r", ordinal = 1)
        val request = ToolActivity("b", "Move", kind = "handoff_request", runId = "r", ordinal = 2, handoffRequest = HandoffRequest("b", "t", HandoffRequestStatus.Pending))
        val entries = conversationTimeline(emptyList(), listOf(work, request))
        assertEquals(2, entries.size)
        assertTrue(request.standalone)
    }

    @Test fun movedCopiesHideFromTheListOnlyWhenTheContinuationIsListed() {
        val copy = ThreadSummary("old", "p", "Copy", handoff = ThreadHandoff(HandoffState.Departed, "h", "env", "Here", threadId = "new"))
        val continuation = ThreadSummary("new", "p", "Continues")
        assertEquals(listOf("old", "new"), threadListRows(listOf(copy, continuation)).map { it.id })
        assertEquals(listOf("new"), threadListRows(listOf(copy, continuation), "env").map { it.id })
        assertEquals(listOf("old"), threadListRows(listOf(copy), "env").map { it.id })
        val named = listOf(copy.copy(handoff = null), continuation.copy(movedFrom = ThreadTarget("env", "old")))
        assertEquals(listOf("new"), threadListRows(named, "env").map { it.id })
    }

    @Test fun aDepartedThreadReplacesTheComposerAndOpensTheContinuation() {
        var opened: Pair<String, String>? = null
        val moved = ThreadHandoff(HandoffState.Departed, "h", "env-b", "Mac mini", threadId = "t2")
        compose.setContent { MaterialTheme { Conversation(state(moved), {}, {}, { _, _, _ -> }, handoff = HandoffUi(machineNames = mapOf("env-b" to "Mac mini"), onOpenThere = { e, t -> opened = e to t })) } }
        compose.onNodeWithText("This thread continues on Mac mini").assertExists()
        compose.onAllNodesWithText("Reply…").assertCountEquals(0)
        compose.onNodeWithText("Open on Mac mini").performClick()
        compose.runOnIdle { assertEquals("env-b" to "t2", opened) }
    }

    @Test fun aDepartedThreadOnAnUnsavedMachineSaysHowToFollowIt() {
        val moved = ThreadHandoff(HandoffState.Departed, "h", "env-b", "Mac mini", threadId = "t2")
        compose.setContent { MaterialTheme { Conversation(state(moved), {}, {}, { _, _, _ -> }) } }
        compose.onNodeWithText("This copy is read-only. Add Mac mini in Trefoil to follow it there.").assertExists()
        compose.onAllNodesWithText("Open on Mac mini").assertCountEquals(0)
    }

    @Test fun aDepartingThreadClosesTheComposer() {
        compose.setContent { MaterialTheme { Conversation(state(ThreadHandoff(HandoffState.Departing, "h", "env-b", "Mac mini")), {}, {}, { _, _, _ -> }) } }
        compose.onNodeWithText("Moving to Mac mini…").assertExists()
        compose.onAllNodesWithText("Reply…").assertCountEquals(0)
    }

    @Test fun aPendingMoveKeepsTheComposerAndOffersKeepItHere() {
        var cancelled: Pair<String, String?>? = null
        compose.setContent { MaterialTheme { Conversation(state(ThreadHandoff(HandoffState.Pending, "h", "env-b", "Mac mini")), {}, {}, { _, _, _ -> }, handoff = HandoffUi(canMove = true, onCancel = { t, i -> cancelled = t to i })) } }
        compose.onNodeWithText("Moving to Mac mini when this turn ends").assertExists()
        compose.onNodeWithText("Reply…").assertExists()
        compose.onNodeWithText("Keep it here").performClick()
        compose.runOnIdle { assertEquals("t" to null, cancelled) }
    }

    @Test fun aFailedMoveCanBeDismissed() {
        compose.setContent { MaterialTheme { Conversation(state(ThreadHandoff(HandoffState.Failed, "h", "env-b", "Mac mini", lastError = "Disk full")), {}, {}, { _, _, _ -> }) } }
        compose.onNodeWithText("Could not move to Mac mini").assertExists()
        compose.onNodeWithText("Disk full").assertExists()
        compose.onAllNodesWithText("Try again").assertCountEquals(0)
        compose.onNodeWithText("Dismiss").performClick()
        compose.onAllNodesWithText("Could not move to Mac mini").assertCountEquals(0)
    }

    @Test fun withoutAHandoffNothingChanges() {
        compose.setContent { MaterialTheme { Conversation(state(null), {}, {}, { _, _, _ -> }) } }
        compose.onNodeWithText("Reply…").assertExists()
        compose.onAllNodes(hasTestTag("thread-handoff:pending") or hasTestTag("thread-handoff:departed")).assertCountEquals(0)
    }

    @Test fun theMoveMessageRendersAsADivider() {
        val messages = listOf(ConversationMessage("thread:import:0a1b:continue", "user", "Continue from here", linkedSender = true, linkedSenderEnvironmentId = "env-a"))
        compose.setContent { MaterialTheme { Conversation(state(null, messages), {}, {}, { _, _, _ -> }, handoff = HandoffUi(machineNames = mapOf("env-a" to "Laptop"))) } }
        compose.onNodeWithText("Thread moved from Laptop").assertExists()
        compose.onAllNodesWithText("Continue from here").assertCountEquals(0)
    }

    @Test fun pendingRequestMovesToThePickedMachineOrDeclines() {
        val request = HandoffRequest("i", "t", HandoffRequestStatus.Pending, environmentId = "b", label = "B", projectId = "p9")
        val starts = mutableListOf<List<String?>>()
        val cancels = mutableListOf<Pair<String, String?>>()
        val options = listOf(ThreadHandoffOption("a", "A"), ThreadHandoffOption("b", "B"), ThreadHandoffOption("c", "C", reason = "Offline"))
        compose.setContent { MaterialTheme { HandoffRequestCard(request, HandoffUi(canMove = true, options = mapOf("t" to HandoffOptionsLoad.Loaded(options)),
            onStart = { t, e, p, i -> starts += listOf(t, e, p, i) }, onCancel = { t, i -> cancels += t to i })) } }
        compose.onNodeWithTag("handoff-target:c").assertIsNotEnabled()
        // The agent's suggestion comes with its project.
        compose.onNodeWithText("Move").performClick()
        compose.onNodeWithTag("handoff-target:a").performClick()
        compose.onNodeWithText("Move").performClick()
        compose.onNodeWithText("Not now").performClick()
        compose.runOnIdle {
            assertEquals(listOf(listOf("t", "b", "p9", "i"), listOf("t", "a", null, "i")), starts)
            assertEquals(listOf("t" to "i"), cancels)
        }
    }

    @Test fun pendingRequestNeedsAProjectPickWhenTheMachineAsks() {
        val request = HandoffRequest("i", "t", HandoffRequestStatus.Pending)
        val starts = mutableListOf<List<String?>>()
        val option = ThreadHandoffOption("a", "A", reason = "No project", projectSelectionRequired = true, projectChoices = listOf(HandoffProjectChoice("p1", "Trefoil", "/src/trefoil")))
        compose.setContent { MaterialTheme { HandoffRequestCard(request, HandoffUi(canMove = true, options = mapOf("t" to HandoffOptionsLoad.Loaded(listOf(option))), onStart = { t, e, p, i -> starts += listOf(t, e, p, i) })) } }
        compose.onNodeWithTag("handoff-target:a").performClick()
        compose.onNodeWithText("Move").assertIsNotEnabled()
        compose.onNodeWithTag("handoff-project:p1").performClick()
        compose.onNodeWithText("Move").performClick()
        compose.runOnIdle { assertEquals(listOf(listOf("t", "a", "p1", "i")), starts) }
    }

    @Test fun aFailedOptionsReadOffersTryAgainAndADroppedReadReloads() {
        val request = HandoffRequest("i", "t", HandoffRequestStatus.Pending)
        val loads = mutableListOf<String>()
        var load by androidx.compose.runtime.mutableStateOf<HandoffOptionsLoad?>(HandoffOptionsLoad.Failed("The Mac mini is offline."))
        compose.setContent { MaterialTheme { HandoffRequestCard(request, HandoffUi(canMove = true, options = load?.let { mapOf("t" to it) }.orEmpty(), onLoadOptions = { loads += it })) } }
        compose.onNodeWithText("The Mac mini is offline.").assertExists()
        compose.onNodeWithText("Try again").performClick()
        compose.runOnIdle { assertEquals(listOf("t"), loads); load = null }
        compose.runOnIdle { assertEquals("A reconnect drops the read and the card asks again", listOf("t", "t"), loads) }
    }

    @Test fun anUnanswerableRequestSaysWhyOnlyWhenThereIsACause() {
        val request = HandoffRequest("i", "t", HandoffRequestStatus.Pending, environmentId = "b", label = "B")
        compose.setContent { MaterialTheme { androidx.compose.foundation.layout.Column {
            HandoffRequestCard(request, HandoffUi(blockedReason = "Only someone who can run agents on this machine can move it or decline."))
            HandoffRequestCard(request.copy(itemId = "j"), HandoffUi())
        } } }
        compose.onNodeWithText("Suggested machine: B. Only someone who can run agents on this machine can move it or decline.").assertExists()
        compose.onNodeWithText("Suggested machine: B.").assertExists()
        compose.onAllNodesWithText("Reconnect", substring = true).assertCountEquals(0)
    }

    @Test fun answeredAndInheritedRequestsAreOneLine() {
        compose.setContent { MaterialTheme { androidx.compose.foundation.layout.Column {
            HandoffRequestCard(HandoffRequest("a", "t", HandoffRequestStatus.Accepted, acceptedLabel = "B"), HandoffUi(canMove = true))
            HandoffRequestCard(HandoffRequest("b", "t", HandoffRequestStatus.Pending, inherited = true), HandoffUi(canMove = true))
        } } }
        compose.onNodeWithText("Move this thread · Accepted for B").assertExists()
        compose.onNodeWithText("Move this thread · Waiting in the original thread").assertExists()
        compose.onAllNodesWithText("Not now").assertCountEquals(0)
    }

    @Test fun continueElsewhereMovesToThePickedMachineAndProject() {
        val starts = mutableListOf<List<String?>>()
        var closed = false
        val options = listOf(ThreadHandoffOption("a", "A"), ThreadHandoffOption("c", "C", reason = "No project", projectSelectionRequired = true,
            projectChoices = listOf(HandoffProjectChoice("p1", "Trefoil", "/src/trefoil"))))
        compose.setContent { MaterialTheme { ContinueElsewhereContent("t", HandoffUi(canMove = true, options = mapOf("t" to HandoffOptionsLoad.Loaded(options)),
            sheetError = "Could not move the thread.", onStart = { t, e, p, i -> starts += listOf(t, e, p, i) }, onCloseSheet = { closed = true })) } }
        compose.onNodeWithText("Continue on another machine").assertExists()
        compose.onNodeWithText("Could not move the thread.").assertExists()
        // Two machines can take it, so none is preselected.
        compose.onNodeWithText("Move").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("handoff-target:a").performScrollTo().performClick()
        compose.onNodeWithText("Move").performScrollTo().performClick()
        compose.onNodeWithTag("handoff-target:c").performScrollTo().performClick()
        compose.onNodeWithText("Move").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("handoff-project:p1").performScrollTo().performClick()
        compose.onNodeWithText("Move").performScrollTo().performClick()
        compose.onNodeWithText("Cancel").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(listOf(listOf("t", "a", null, null), listOf("t", "c", "p1", null)), starts)
            assertTrue(closed)
        }
    }

    @Test fun continueElsewhereWaitsWhileAMoveIsInFlight() {
        val options = listOf(ThreadHandoffOption("a", "A"))
        compose.setContent { MaterialTheme { ContinueElsewhereContent("t", HandoffUi(canMove = true, options = mapOf("t" to HandoffOptionsLoad.Loaded(options)), busy = setOf(handoffBusyKey("t")))) } }
        compose.onNodeWithText("Moving…").assertIsNotEnabled()
    }

    @Test fun theThreadMenuOffersTheMoveOnlyWhenGiven() {
        val thread = ThreadSummary("t", "p", "T")
        val state = ClientState(environment = SavedEnvironment("env", "Here", "https://here.example", "unused"), connection = ConnectionStatus.Connected,
            canWriteThreads = true, selectedThreadId = "t", threads = listOf(thread))
        var opened = 0
        var offered by androidx.compose.runtime.mutableStateOf(true)
        compose.setContent { MaterialTheme { androidx.compose.foundation.layout.Box {
            ThreadActionsDropdown(state, thread, { _, _, _ -> }, expanded = true, onExpandedChange = {}, onContinueElsewhere = if (offered) ({ opened++ }) else null)
        } } }
        compose.onNodeWithText("Continue on another machine…").performClick()
        compose.runOnIdle { assertEquals(1, opened); offered = false }
        compose.onAllNodesWithText("Continue on another machine…").assertCountEquals(0)
    }

    @Test fun aThreadAwaitingATakeOverOffersItAboveTheComposer() {
        var adopted: Pair<String, String>? = null
        val adoption = ThreadAdoption("env", "t", "Laptop")
        compose.setContent { MaterialTheme { Conversation(state(null), {}, {}, { _, _, _ -> }, handoff = HandoffUi(adoption = adoption, canAdopt = true, onAdopt = { e, t -> adopted = e to t })) } }
        compose.onNodeWithText("This thread was moved here over a limited link").assertExists()
        compose.onNodeWithText("Its agent can change only what Laptop started here and cannot use this machine's links, until you take it over.").assertExists()
        compose.onNodeWithText("Reply…").assertExists()
        compose.onNodeWithText("Take over").performClick()
        compose.runOnIdle { assertEquals("env" to "t", adopted) }
    }

    @Test fun takeOverIsDisabledWhileDisconnectedAndShowsARefusal() {
        val adoption = ThreadAdoption("env", "t", "Laptop", error = "Only the owner can take this thread over.")
        compose.setContent { MaterialTheme { AdoptThreadCard(adoption, HandoffUi(adoption = adoption, canAdopt = false, adoptBlockedReason = "Reconnect to take it over.")) } }
        compose.onNodeWithText("Take over").assertIsNotEnabled()
        compose.onNodeWithText("Reconnect to take it over.").assertExists()
        compose.onNodeWithText("Only the owner can take this thread over.").assertExists()
    }

    @Test fun takeOverWaitsWhileOneIsInFlight() {
        val adoption = ThreadAdoption("env", "t", "", inFlight = true)
        compose.setContent { MaterialTheme { AdoptThreadCard(adoption, HandoffUi(adoption = adoption, canAdopt = true)) } }
        compose.onNodeWithText("Taking over…").assertIsNotEnabled()
        compose.onNodeWithText("Its agent can change only what the machine it came from started here and cannot use this machine's links, until you take it over.").assertExists()
    }

    @Test fun anUncertainTakeOverWaitsForTheThreadListBeforeAnotherTap() {
        val adoption = ThreadAdoption("env", "t", "Laptop", uncertain = true)
        compose.setContent { MaterialTheme { AdoptThreadCard(adoption, HandoffUi(adoption = adoption, canAdopt = true)) } }
        compose.onNodeWithText("Take over").assertIsNotEnabled()
        compose.onNodeWithText("Checking whether it was taken over…").assertExists()
    }
}
