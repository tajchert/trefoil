package com.tajchert.trefoil.ui.shell

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.ui.ShellStart
import com.tajchert.trefoil.ui.TrefoilApp
import com.tajchert.trefoil.ui.adaptive.Fold
import com.tajchert.trefoil.ui.adaptive.FoldOrientation
import com.tajchert.trefoil.ui.adaptive.LocalFold
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The conversation header's "Full screen" action: hides the thread list beside the thread, also across a book-posture hinge. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w673dp-h841dp")
class FullScreenShellTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val environment = SavedEnvironment("fixture", "Fixture", "https://fixture.invalid", "fixture")
    private val state = ClientState(environment = environment, connection = ConnectionStatus.Connected, canWrite = true, canRead = true,
        projects = listOf(Project("p", "Project")), threads = listOf(ThreadSummary("t", "p", "Fixture thread"), ThreadSummary("u", "p", "Other thread")),
        selectedThreadId = "t", localServers = LocalServerCatalog(supported = false))
    private val bookFold = Fold(FoldOrientation.Vertical, 330f, 343f, separating = true, halfOpened = true)
    private val fold = mutableStateOf<Fold?>(null)

    private fun setApp(initial: Fold?, start: ShellStart = ShellStart(showThread = true), clientState: ClientState = state) {
        fold.value = initial
        compose.setContent {
            CompositionLocalProvider(LocalFold provides fold.value) {
                TrefoilApp(clientState, listOf(environment), { _, _, _ -> }, {}, {}, {}, {}, { _, _, _ -> }, null, {}, {}, {}, {}, {}, {}, {}, start = start)
            }
        }
    }

    private fun pane(title: String) = SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, title)
    private fun inList(text: String) = compose.onNode(hasText(text) and hasAnyAncestor(pane("Thread list")))
    private fun fullScreen() = compose.onNode(hasContentDescription(FullScreenLabel) and hasClickAction())
    private fun showList() = compose.onNodeWithContentDescription("Show thread list")
    private fun systemBack() = compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }

    @Test fun bookPostureFullScreenSpansTheHingeAndBackRestoresTheList() {
        setApp(bookFold)
        inList("Other thread").assertIsDisplayed()
        fullScreen().performClick()
        inList("Other thread").assertDoesNotExist()
        fullScreen().assertDoesNotExist()
        showList().assertExists()
        systemBack()
        inList("Other thread").assertIsDisplayed()
        fullScreen().assertExists()
    }

    @Test fun bookPostureShowThreadListRestoresTheList() {
        setApp(bookFold)
        fullScreen().performClick()
        showList().performClick()
        inList("Other thread").assertIsDisplayed()
    }

    @Test fun flatTwoPanesFullScreenHidesTheList() {
        setApp(null)
        fullScreen().performClick()
        inList("Other thread").assertDoesNotExist()
        showList().performClick()
        inList("Other thread").assertIsDisplayed()
    }

    @Test fun foldingAndUnfoldingKeepsFullScreenAndTheListReachable() {
        setApp(null)
        fullScreen().performClick()
        fold.value = bookFold
        compose.waitForIdle()
        inList("Other thread").assertDoesNotExist()
        showList().assertExists()
        fold.value = null
        compose.waitForIdle()
        showList().performClick()
        inList("Other thread").assertIsDisplayed()
    }

    @Test fun anOpenSidePanelOnTheHingeHidesTheAction() {
        setApp(bookFold, ShellStart(showThread = true, sidePanelTab = "Agents"),
            state.copy(subagents = listOf(Subagent("a", "t", origin = "app_owned", status = "running", driver = "codex", title = "Explore code", childThreadId = "child"))))
        fullScreen().assertDoesNotExist()
        showList().assertExists()
    }

    @Test fun noThreadNoAction() {
        setApp(bookFold, ShellStart(), state.copy(selectedThreadId = null))
        fullScreen().assertDoesNotExist()
    }
}

/** A phone keeps one pane: there is no list beside the thread to hide. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h800dp")
class FullScreenPhoneTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun phoneHasNoFullScreenAction() {
        val environment = SavedEnvironment("fixture", "Fixture", "https://fixture.invalid", "fixture")
        val state = ClientState(environment = environment, connection = ConnectionStatus.Connected, canWrite = true, canRead = true,
            projects = listOf(Project("p", "Project")), threads = listOf(ThreadSummary("t", "p", "Fixture thread")), selectedThreadId = "t",
            localServers = LocalServerCatalog(supported = false))
        compose.setContent { TrefoilApp(state, listOf(environment), { _, _, _ -> }, {}, {}, {}, {}, { _, _, _ -> }, null, {}, {}, {}, {}, {}, {}, {}, start = ShellStart(showThread = true)) }
        compose.onNodeWithText("Fixture thread").assertExists()
        compose.onNode(hasContentDescription(FullScreenLabel)).assertDoesNotExist()
    }
}
