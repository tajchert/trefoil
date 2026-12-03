package com.tajchert.trefoil.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.tajchert.trefoil.core.model.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ComposerSlashMenuTest {
    @get:Rule val compose = createComposeRule()

    @Test fun detectsSlashTriggersAndIgnoresFilePaths() {
        assertEquals(SlashTrigger(0, 1, ""), detectSlashTrigger("/", 1))
        assertEquals(SlashTrigger(0, 5, "comp"), detectSlashTrigger("/comp", 5))
        assertEquals(SlashTrigger(6, 12, "skill"), detectSlashTrigger("hello /skill", 12))
        assertNull(detectSlashTrigger("/Users/me/file", 14))
        assertNull(detectSlashTrigger("https://a.test", 14))
        assertNull(detectSlashTrigger("/compact ", 9))
        assertNull(detectSlashTrigger("/comp", 2))
    }

    @Test fun buildsFiltersAndRanksBuiltInProviderCommandsAndSkills() {
        val model = ModelOption("antigravity", "gemini-4-neon", "Gemini 4 Neon")
        val state = ClientState(
            connection = ConnectionStatus.Connected,
            canWrite = true,
            sideChatsSupported = true,
            threads = listOf(ThreadSummary("t1", "p1", "Main", latestUserMessageAt = "2026-12-01T00:00:00Z")),
            selectedThreadId = "t1",
            selectedModel = model,
            models = listOf(model),
            providerCommands = mapOf(
                "antigravity" to ProviderCommandCatalog(
                    slashCommands = listOf(
                        ProviderSlashCommand("compact", "Summarize conversation context"),
                        ProviderSlashCommand("plan", "Switch to planning mode"),
                    ),
                    skills = listOf(
                        ProviderSkill("run-workflow", shortDescription = "Run a Python workflow script"),
                    ),
                ),
            ),
        )
        val allAtStart = buildSlashMenuItems(SlashTrigger(0, 1, ""), state, draft = null)
        assertEquals(listOf("/model", "/side", "/btw", "/compact", "/plan", "/skill:run-workflow"), allAtStart.map { it.label })

        val midSentence = buildSlashMenuItems(SlashTrigger(6, 7, ""), state, draft = null)
        assertEquals(listOf("/model", "/skill:run-workflow"), midSentence.map { it.label })

        val filtered = buildSlashMenuItems(SlashTrigger(0, 5, "comp"), state, draft = null)
        assertEquals(listOf("/compact"), filtered.map { it.label })

        val skillFiltered = buildSlashMenuItems(SlashTrigger(0, 10, "skill:run"), state, draft = null)
        assertEquals(listOf("/skill:run-workflow"), skillFiltered.map { it.label })

        // /btw works like /side for starting a side chat
        assertEquals("check logs", sideChatQuestion("/btw check logs", state, isDraft = false))
    }

    @Test fun appliesReplacementAndPlacesCaretAfterInsertedCommand() {
        val initial = TextFieldValue("/comp", TextRange(5))
        val updated = applySlashMenuSelection(initial, SlashTrigger(0, 5, "comp"), "/compact ")
        assertEquals("/compact ", updated.text)
        assertEquals(TextRange(9), updated.selection)
    }

    @Test fun typingSlashShowsMenuAndSelectingCommandInsertsItIntoComposer() {
        val model = ModelOption("antigravity", "gemini-4-neon", "Gemini 4 Neon")
        val state = ClientState(
            connection = ConnectionStatus.Connected,
            canWrite = true,
            environment = SavedEnvironment("env1", "Env", "https://e.test", "t"),
            threads = listOf(ThreadSummary("t1", "p1", "Main")),
            selectedThreadId = "t1",
            selectedModel = model,
            models = listOf(model),
            providerCommands = mapOf(
                "antigravity" to ProviderCommandCatalog(
                    slashCommands = listOf(ProviderSlashCommand("compact", "Summarize context")),
                    skills = listOf(ProviderSkill("run-workflow", shortDescription = "Run workflow")),
                ),
            ),
        )
        compose.setContent {
            MaterialTheme {
                Conversation(rawState = state, send = {}, interrupt = {}, respond = { _, _, _ -> })
            }
        }
        compose.onNode(hasSetTextAction()).performTextInput("/")
        compose.onNodeWithTag("slash-command-menu").assertIsDisplayed()
        compose.onNodeWithText("/model").assertIsDisplayed()
        compose.onNodeWithText("/compact").assertIsDisplayed()
        compose.onNodeWithText("/skill:run-workflow").assertIsDisplayed()

        compose.onNodeWithText("/compact").performClick()
        compose.onNode(hasSetTextAction()).assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("/compact ")))
        compose.onNodeWithTag("slash-command-menu").assertDoesNotExist()
    }
}
