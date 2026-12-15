package com.tajchert.trefoil.ui

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.junit4.StateRestorationTester
import com.tajchert.trefoil.core.model.*
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h800dp")
class ConnectionNavigationTest {
    @get:Rule val compose = createComposeRule()
    private val environment = SavedEnvironment("fixture", "Fixture", "https://fixture.invalid", "fixture")
    private val fixture = ClientState(environment = environment, connection = ConnectionStatus.Connected,
        projects = listOf(Project("p", "Project")), threads = listOf(ThreadSummary("t", "p", "Fixture thread")))

    private val limited = fixture.copy(canReadUsage = true, providers = listOf(ProviderInstance("a", "codex", "Codex",
        usageLimits = ProviderUsageLimits("", listOf(UsageLimitWindow("w", "weekly", "Weekly", 62.0))))))
    private fun setApp(state: ClientState, onOpenUsage: () -> Unit) = compose.setContent {
        TrefoilApp(state, listOf(environment), { _, _, _ -> }, {}, {}, {}, {}, { _, _, _ -> }, null, {}, {}, {}, {}, {}, {}, {}, onOpenUsage = onOpenUsage)
    }
    private fun limitChip() = compose.onNode(hasContentDescription("Limits and usage", substring = true) and hasClickAction())

    @Test fun limitsAndUsageOpensFromOverflowMenu() {
        var opened = 0
        setApp(limited) { opened++ }
        compose.onNodeWithContentDescription("More").performClick()
        compose.onNodeWithText("Limits & usage").performClick()
        compose.onNodeWithText("Offline · showing last known data").assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, opened) }
    }

    @Test fun limitChipShowsTightestLimitAndOpensTheScreen() {
        var opened = 0
        setApp(limited) { opened++ }
        compose.onNode(hasContentDescription("38% left", substring = true) and hasClickAction()).assertExists()
        limitChip().performClick()
        compose.onNodeWithText("Limits & usage").assertExists()
        compose.runOnIdle { assertEquals(1, opened) }
    }

    @Test fun limitChipWithoutDataIsIconOnly() {
        setApp(fixture.copy(canReadUsage = true)) {}
        compose.onNodeWithContentDescription("Limits and usage").assertHasClickAction()
        compose.onAllNodesWithText("%", substring = true).assertCountEquals(0)
    }

    @Test fun disconnectedOpensCachedLimitsWithoutFetching() {
        var opened = 0
        val state = mutableStateOf(limited.copy(connection = ConnectionStatus.Disconnected, canReadUsage = false))
        compose.setContent {
            TrefoilApp(state.value, listOf(environment), { _, _, _ -> }, {}, {}, {}, {}, { _, _, _ -> }, null, {}, {}, {}, {}, {}, {}, {}, onOpenUsage = { opened++ })
        }
        limitChip().performClick()
        compose.onNodeWithText("Offline · showing last known data").assertExists()
        compose.runOnIdle { assertEquals(0, opened) }
        // The fetch happens once the connection can read usage.
        compose.runOnIdle { state.value = limited }
        compose.runOnIdle { assertEquals(1, opened) }
    }

    @Test fun disconnectedOverflowEntryOpensCachedLimitsWithoutFetching() {
        var opened = 0
        setApp(limited.copy(connection = ConnectionStatus.Disconnected, canReadUsage = false)) { opened++ }
        compose.onNodeWithContentDescription("More").performClick()
        compose.onNodeWithText("Limits & usage").performClick()
        compose.onNodeWithText("Offline · showing last known data").assertExists()
        compose.runOnIdle { assertEquals(0, opened) }
    }

    @Test fun machinesScreenNoLongerRepeatsLimits() {
        compose.setContent { TrefoilTheme { MachinesScreen(limited, listOf(environment), {}, {}, {}, {}, {}, {}) } }
        compose.onNodeWithText("Machines").assertExists()
        compose.onAllNodesWithText("left", substring = true).assertCountEquals(0)
        compose.onNodeWithContentDescription("Open usage").assertDoesNotExist()
    }

    @Test fun restoredPhoneDetailWithoutSelectionReturnsToList() {
        val state = mutableStateOf(fixture)
        var restoring = false
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            TrefoilApp(if (restoring) fixture else state.value, listOf(environment), { _, _, _ -> }, {},
                { state.value = state.value.copy(selectedThreadId = it) }, {}, {}, { _, _, _ -> }, null, {}, {}, {}, {}, {}, {}, {})
        }
        compose.onNodeWithText("Fixture thread").performClick()
        compose.onNodeWithContentDescription("Search").assertDoesNotExist()
        // Simulate process recreation: save the detail destination, but restore a fresh client state.
        restoring = true
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Pick a thread").assertDoesNotExist()
        compose.onNodeWithContentDescription("Search").assertExists()
        compose.onNodeWithText("Fixture thread").assertExists()
    }

    @Test fun shortReconnectDoesNotFlashBannerAndBusyConversationHasNoBanner() {
        compose.mainClock.autoAdvance = false
        val state = mutableStateOf(fixture.copy(connection = ConnectionStatus.Reconnecting))
        compose.setContent { TrefoilTheme { ConnectionBanner(state.value, {}) } }
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithText("Reconnecting…").assertDoesNotExist()
        compose.runOnIdle { state.value = fixture.copy(busy = true) }
        compose.mainClock.advanceTimeBy(2_000)
        compose.onNodeWithText("Connecting…").assertDoesNotExist()
        compose.onNodeWithText("Reconnecting…").assertDoesNotExist()
    }

    @Test fun longReconnectShowsBannerAndErrorAppearsImmediatelyAtSameHeight() {
        compose.mainClock.autoAdvance = false
        val state = mutableStateOf(fixture.copy(connection = ConnectionStatus.Connecting))
        compose.setContent { TrefoilTheme { ConnectionBanner(state.value, {}) } }
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithText("Connecting…").assertDoesNotExist()
        // Connecting -> Reconnecting is one continuous attempt and must not restart the delay.
        compose.runOnIdle { state.value = state.value.copy(connection = ConnectionStatus.Reconnecting) }
        compose.mainClock.advanceTimeBy(600)
        val height = compose.onRoot().fetchSemanticsNode().size.height
        compose.onNodeWithText("Reconnecting…").assertExists()
        compose.runOnIdle { state.value = fixture.copy(connection = ConnectionStatus.Error, error = "Connection lost") }
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText("Connection lost").assertExists()
        assertEquals(height, compose.onRoot().fetchSemanticsNode().size.height)
    }

    @Test fun aRejectedSignInKeepsOnePersistentBannerWithPairAgain() {
        compose.mainClock.autoAdvance = false
        var pairs = 0; var reconnects = 0
        val rejection = "This device was revoked; pair again."
        val state = mutableStateOf(fixture.copy(connection = ConnectionStatus.Error, error = rejection))
        compose.setContent { TrefoilTheme { ConnectionBanner(state.value, { reconnects++ }, signInRejection = rejection, pairAgain = { pairs++ }) } }
        // The host's own reason, once, with Pair again and no Reconnect.
        compose.onNodeWithText(rejection).assertExists()
        compose.onNodeWithText("Reconnect").assertDoesNotExist()
        // A connect the user starts clears the client's error; the banner neither hides nor flashes "Connecting…".
        compose.runOnIdle { state.value = fixture.copy(connection = ConnectionStatus.Connecting) }
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText(rejection).assertExists()
        compose.onNodeWithText("Reconnect").assertDoesNotExist()
        // That connect failed for another reason (offline): its own error with Reconnect, and Pair again stays.
        val offline = "Could not reach the server. Check the network."
        compose.runOnIdle { state.value = fixture.copy(connection = ConnectionStatus.Error, error = offline) }
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText(offline).assertExists()
        compose.onNodeWithText(rejection).assertDoesNotExist()
        compose.onNodeWithText("Reconnect").performClick()
        compose.onNodeWithText("Pair again").performClick()
        assertEquals(1, reconnects); assertEquals(1, pairs)
    }

    @Test fun errorsDuringInitialConnectionDoNotWaitForDelay() {
        compose.mainClock.autoAdvance = false
        compose.setContent { TrefoilTheme { ConnectionBanner(fixture.copy(connection = ConnectionStatus.Connecting, error = "Failed"), {}) } }
        compose.onNodeWithText("Failed").assertExists()
    }
}
