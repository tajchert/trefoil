package com.tajchert.trefoil.ui

import androidx.compose.ui.test.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.junit4.createComposeRule
import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.session.ComposerDraftKey
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** `/` and `$` completion in the New thread prompt, typed through the real sheet. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NewThreadCommandMenuTest {
    @get:Rule val compose = createComposeRule()

    private val codex = ModelOption("codex", "gpt-a", "Model A")
    private val claude = ModelOption("claude", "sonnet", "Model B")
    private val skill = ProviderSkill("pdf", "/skills/pdf", displayName = "PDF tools", shortDescription = "Read and fill PDFs")
    private val review = ProviderSlashCommand("review", description = "Review the diff")
    // Side chats and a selected thread are on offer in the state, so any side-chat row in the new-thread menu would be a real leak.
    private val state = ClientState(
        environment = SavedEnvironment("env", "Fixture", "https://fixture.invalid", "fixture-token"), connection = ConnectionStatus.Connected,
        projects = listOf(Project("p1", "Alpha", "/alpha"), Project("p2", "Beta", "/beta")),
        threads = listOf(ThreadSummary("t1", "p1", "Thread")), selectedThreadId = "t1", messages = listOf(ConversationMessage("m", "user", "hi")),
        models = listOf(codex, claude), providers = listOf(ProviderInstance("codex", "codex"), ProviderInstance("claude", "claude")),
        canWrite = true, sideChatsSupported = true,
    )

    private val loads = mutableListOf<Pair<String, String>>()
    private val updates = mutableListOf<Pair<ComposerDraftKey, String>>()
    private val commands = ComposerCommandsUi(
        peek = { _, _ -> null },
        load = { instance, cwd -> loads += instance to cwd; ProviderCommandCatalog(instance, cwd, listOf(review), listOf(skill)) },
        revision = { _, _ -> "r" }, debounceMs = 0,
    )

    private fun sheet(s: ClientState = state) = compose.setContent {
        TrefoilTheme {
            NewThreadSheetContent(s, {}, { _, _ -> }, composerDrafts = ComposerDraftUi(update = { key, text, _, _, _, _, _, _ -> updates += key to text }), commands = commands)
        }
    }

    private fun type(text: String) = compose.onNodeWithText("What should the agent do?").performTextInput(text)
    private fun row(key: String) = compose.onNodeWithTag("composer-command:$key")

    @Test fun slashOpensTheMenuWithCommandsAndSkillsButNoSideChat() {
        sheet()
        compose.onNodeWithTag("composer-command-menu").assertDoesNotExist()
        type("/")
        compose.waitUntil { compose.onAllNodesWithTag("composer-command:pcmd:review").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("composer-command-menu").assertIsDisplayed()
        row("cmd:model").assertIsDisplayed()
        row("pcmd:review").assertIsDisplayed()
        row("skill:pdf").assertIsDisplayed()
        row("cmd:side").assertDoesNotExist()
        row("cmd:btw").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf("codex" to "/alpha"), loads) }
    }

    @Test fun choosingASkillInsertsItsNameAndPersistsTheDraft() {
        sheet()
        type("fix \$pd")
        compose.waitUntil { compose.onAllNodesWithTag("composer-command:skill:pdf").fetchSemanticsNodes().isNotEmpty() }
        row("skill:pdf").performClick()
        compose.onNodeWithText("fix \$pdf ").assertExists()
        compose.onNodeWithTag("composer-command-menu").assertDoesNotExist()
        compose.runOnIdle { assertEquals(ComposerDraftKey.NewThread("env", "p1") to "fix \$pdf ", updates.last()) }
    }

    @Test fun choosingACommandInsertsItAtTheStart() {
        sheet()
        type("/rev")
        compose.waitUntil { compose.onAllNodesWithTag("composer-command:pcmd:review").fetchSemanticsNodes().isNotEmpty() }
        row("pcmd:review").performClick()
        compose.onNodeWithText("/review ").assertExists()
    }

    @Test fun switchingProjectLoadsTheOtherProjectsFolder() {
        sheet()
        type("/")
        compose.waitUntil { loads.isNotEmpty() }
        // Focusing the field collapsed the project list to its pill; open it again, then pick.
        compose.onNodeWithContentDescription("Project: Alpha").performScrollTo().performClick()
        compose.onNode(hasText("Beta") and hasClickAction()).performScrollTo().performClick()
        compose.waitUntil { loads.size >= 2 }
        compose.runOnIdle { assertEquals(listOf("codex" to "/alpha", "codex" to "/beta"), loads) }
        compose.onNodeWithTag("composer-command-menu").assertIsDisplayed()
    }

    @Test fun switchingModelLoadsTheOtherProvider() {
        sheet()
        type("/")
        compose.waitUntil { loads.isNotEmpty() }
        compose.onNodeWithContentDescription("Model: Model A").performScrollTo().performClick()
        compose.onNodeWithContentDescription("claude").performClick()
        compose.onNodeWithText("Model B").performClick()
        compose.waitUntil { loads.size >= 2 }
        compose.runOnIdle { assertEquals("claude" to "/alpha", loads.last()) }
    }

    @Test fun modelOpensTheSheetsOwnPickerAndRemovesTheTrigger() {
        sheet()
        type("/mo")
        compose.waitUntil { compose.onAllNodesWithTag("composer-command:cmd:model").fetchSemanticsNodes().isNotEmpty() }
        row("cmd:model").performClick()
        compose.onNodeWithContentDescription("claude").assertExists()
        compose.onNodeWithTag("composer-command-menu").assertDoesNotExist()
    }

    @Test fun modelIsNotOfferedWhenThereAreNoModels() {
        sheet(state.copy(models = emptyList()))
        type("/")
        compose.onNodeWithTag("composer-command-menu").assertIsDisplayed()
        row("cmd:model").assertDoesNotExist()
        row("cmd:side").assertDoesNotExist()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun escapeHidesTheMenuUntilTheTriggerChangesAndTheStartChordStillStarts() {
        var started: String? = null
        compose.setContent { TrefoilTheme { NewThreadSheetContent(state, {}, { _, prompt -> started = prompt }, commands = commands) } }
        val field = compose.onNode(isEditable())
        field.performTextInput("/")
        compose.onNodeWithTag("composer-command-menu").assertIsDisplayed()
        field.performKeyInput { pressKey(Key.Escape) }
        compose.onNodeWithTag("composer-command-menu").assertDoesNotExist()
        field.performTextInput("m")
        compose.onNodeWithTag("composer-command-menu").assertDoesNotExist()
        // With the menu open again (a new trigger), Ctrl+Enter still starts with the typed text.
        field.performTextInput(" \$")
        compose.onNodeWithTag("composer-command-menu").assertIsDisplayed()
        field.performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.Enter) } }
        compose.runOnIdle { assertEquals("/m \$", started) }
    }

    @Test fun aMidMessageSlashOffersNoCommandsAndPathsOpenNothing() {
        sheet()
        type("see /usr/bin")
        compose.onNodeWithTag("composer-command-menu").assertDoesNotExist()
    }

    @Test fun aReadOnlyFieldOpensNoMenu() {
        sheet(state.copy(busy = true))
        compose.onNodeWithText("What should the agent do?").assertIsNotEnabled()
        compose.onNodeWithTag("composer-command-menu").assertDoesNotExist()
    }
}
