package com.tajchert.trefoil.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.tajchert.trefoil.core.model.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A streaming reply changes only the transcript: the composer (and its pickers), the thread list, its header and its rows
 * must not recompose for it. Counts compositions through [LocalRecompositionProbe] across simulated text deltas, with the
 * list and the conversation side by side (two panes).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w1280dp-h800dp")
class RecompositionCountTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val environment = SavedEnvironment("fixture", "Fixture", "https://fixture.invalid", "fixture")
    private val model = ModelOption("codex", "gpt", "GPT")
    private val base = ClientState(environment = environment, connection = ConnectionStatus.Connected, canWrite = true, canRead = true, canWriteThreads = true,
        projects = listOf(Project("p", "Project")), models = listOf(model), selectedModel = model,
        threads = listOf(ThreadSummary("t", "p", "Fixture thread", "running"), ThreadSummary("u", "p", "Other thread"), ThreadSummary("v", "p", "Third thread")),
        selectedThreadId = "t", activeRunId = "run", canStop = true, shellLoaded = true, shellLive = true,
        localServers = LocalServerCatalog(supported = false))
    private fun streaming(text: String) = base.copy(messages = listOf(
        ConversationMessage("m0", "user", "Start", runId = "run"),
        ConversationMessage("m1", "assistant", text, streaming = true, runId = "run"),
    ))

    private val state = mutableStateOf(streaming("Hel"))
    private val counts = mutableMapOf<String, Int>()
    // Held once, as MainActivity remembers them: a default argument would be a new holder on every recomposition.
    private val drafts = ComposerDraftUi()
    private val suggestions = PromptSuggestionUi()
    private val commands = ComposerCommandsUi()

    private fun setApp() {
        compose.setContent {
            CompositionLocalProvider(LocalRecompositionProbe provides { name -> counts[name] = (counts[name] ?: 0) + 1 }) {
                TrefoilApp(state.value, listOf(environment), { _, _, _ -> }, {}, {}, {}, {}, { _, _, _ -> }, null, {}, {}, {}, {}, {}, {}, {},
                    composerDrafts = drafts, promptSuggestions = suggestions, composerCommands = commands, start = ShellStart(showThread = true))
            }
        }
        compose.waitForIdle()
    }

    private fun deltas(n: Int) {
        var text = "Hel"
        repeat(n) { i ->
            text += " word$i"
            state.value = streaming(text)
            compose.waitForIdle()
        }
        compose.onNodeWithText(text, substring = true).assertExists()
    }

    @Test fun streamingDeltasRecomposeNeitherTheComposerNorTheThreadList() {
        setApp()
        listOf("ConversationComposer", "ComposerPickers", "ThreadList", "ThreadListHeader", "ThreadRow").forEach { assertTrue("$it composed", (counts[it] ?: 0) > 0) }
        counts.clear()
        deltas(10)
        assertEquals("compositions during 10 text deltas", emptyMap<String, Int>(), counts.toMap())
    }

    @Test fun aChangeTheComposerShowsStillRecomposesIt() {
        setApp()
        counts.clear()
        state.value = state.value.copy(queuedMessages = listOf(QueuedMessage("run", "qm", "Queued follow-up")))
        compose.waitForIdle()
        compose.onNodeWithText("Queued follow-up", substring = true).assertExists()
        assertTrue("composer recomposed for its queue", (counts["ConversationComposer"] ?: 0) > 0)
        assertEquals("thread list skipped the queue", null, counts["ThreadList"])
    }

    @Test fun aChangeTheListShowsStillRecomposesIt() {
        setApp()
        counts.clear()
        state.value = state.value.copy(threads = state.value.threads.map { if (it.id == "u") it.copy(title = "Renamed thread") else it })
        compose.waitForIdle()
        compose.onNodeWithText("Renamed thread").assertExists()
        assertTrue("thread list recomposed for its rows", (counts["ThreadList"] ?: 0) > 0)
    }
}
