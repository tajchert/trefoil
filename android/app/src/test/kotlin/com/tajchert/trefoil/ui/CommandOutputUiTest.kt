package com.tajchert.trefoil.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.tajchert.trefoil.core.model.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.transformWhile
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CommandOutputUiTest {
    @get:Rule val compose = createComposeRule()

    private val command = ToolActivity("cmd", "Run", kind = "command_execution", status = "running", input = "make", output = "stored")
    private val output = MutableStateFlow<CommandOutput?>(null)
    private val opened = mutableListOf<CommandOutputTarget>()
    private var open = 0
    private val state = mutableStateOf(ClientState(selectedThreadId = "t", canRead = true, connection = ConnectionStatus.Connected,
        environment = SavedEnvironment("env", "Fixture", "http://127.0.0.1", ""), commandOutputStreamingSupported = true, activities = listOf(command)))
    private val owner = object : LifecycleOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
    }

    private fun show() = compose.setContent { MaterialTheme {
        CompositionLocalProvider(LocalLifecycleOwner provides owner, LocalCommandOutputStream provides { target ->
            opened += target
            output.filterNotNull().transformWhile { emit(it); it.running }.onStart { open++ }.onCompletion { open-- }
        }) { Conversation(state.value, {}, {}, { _, _, _ -> }) }
    } }
    private fun toggle(label: String) = compose.onNode(SemanticsMatcher("onClickLabel == $label") { it.config.getOrNull(SemanticsActions.OnClick)?.label == label }).performClick()
    private fun update(change: (ToolActivity) -> ToolActivity) = compose.runOnIdle { state.value = state.value.copy(activities = state.value.activities.map(change)) }

    @Test fun onlyTheExpandedRunningRowInTheForegroundStreams() {
        show()
        compose.runOnIdle { assertEquals(0, opened.size) }
        toggle("Expand details")
        compose.runOnIdle { assertEquals(listOf(CommandOutputTarget("env", "t", "t", "cmd")), opened); assertEquals(1, open) }
        // Until the first frame the stored output stays.
        compose.onNodeWithText("stored").assertExists()
        compose.runOnIdle { output.value = CommandOutput("live") }
        compose.onNodeWithText("live").assertExists()
        compose.onNodeWithText("stored").assertDoesNotExist()
        compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.CREATED }
        compose.runOnIdle { assertEquals("backgrounded", 0, open); owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        compose.runOnIdle { assertEquals(1, open) }
        toggle("Collapse details")
        compose.runOnIdle { assertEquals("collapsed", 0, open) }
    }

    @Test fun theSourceItemIsRead() {
        state.value = state.value.copy(activities = listOf(command.copy(sourceThreadId = "source", sourceItemId = "original")))
        show()
        toggle("Expand details")
        compose.runOnIdle { assertEquals(listOf(CommandOutputTarget("env", "t", "source", "original")), opened) }
    }

    @Test fun storedOutputWinsOnceTheCommandEnded() {
        update { it.copy(output = null) }
        show()
        toggle("Expand details")
        compose.runOnIdle { output.value = CommandOutput("live") }
        update { it.copy(status = "completed", exitCode = 0) }
        // The last frame may come after the item's own update.
        compose.runOnIdle { assertEquals(1, open); output.value = CommandOutput("last frame", running = false) }
        compose.onNodeWithText("last frame").assertExists()
        compose.runOnIdle { assertEquals(0, open) }
        update { it.copy(output = "final") }
        compose.onNodeWithText("final").assertExists()
        compose.onNodeWithText("last frame").assertDoesNotExist()
    }

    @Test fun liveOutputReplacesTheLoadButtonUnlessItsStartWasCut() {
        update { it.copy(output = null, outputOmitted = true) }
        show()
        toggle("Expand details")
        compose.onNodeWithText("Load output").assertExists()
        compose.runOnIdle { output.value = CommandOutput("tail", tailCut = true) }
        compose.onNodeWithText("Earlier output not shown").assertExists()
        compose.onNodeWithText("Load output").assertDoesNotExist()
        compose.runOnIdle { output.value = CommandOutput("tail", tailCut = true, running = false) }
        update { it.copy(status = "completed") }
        compose.onNodeWithText("Load output").assertExists()
        compose.onNodeWithText("tail").assertExists()
    }

    @Test fun finishedCommandsAndOlderServersNeverStream() {
        update { it.copy(status = "completed") }
        show()
        toggle("Expand details")
        compose.runOnIdle { assertEquals(0, opened.size); state.value = state.value.copy(commandOutputStreamingSupported = false) }
        update { it.copy(status = "running") }
        compose.onNodeWithText("stored").assertExists()
        compose.runOnIdle { assertEquals(0, opened.size) }
    }

    @Test fun aTruncatedCommandSaysSoAndCopiesItsLogPath() {
        update { it.copy(status = "completed") }
        lateinit var clipboard: androidx.compose.ui.platform.ClipboardManager
        compose.setContent { MaterialTheme {
            clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
            Conversation(state.value, {}, {}, { _, _, _ -> })
        } }
        toggle("Expand details")
        compose.onNodeWithText("Output truncated").assertDoesNotExist()
        update { it.copy(outputTruncated = true) }
        compose.onNodeWithText("Output truncated").assertExists()
        compose.onNodeWithText("Copy log path").assertDoesNotExist()
        update { it.copy(savedOutputPath = "/tmp/run.log") }
        compose.onNodeWithText("Copy log path").performClick()
        compose.runOnIdle { assertEquals("/tmp/run.log", clipboard.getText()?.text) }
    }

    @Test fun theLastLiveFrameCanSayTheOutputWasTruncated() {
        update { it.copy(output = null) }
        show()
        toggle("Expand details")
        compose.runOnIdle { output.value = CommandOutput("tail", running = false, outputTruncated = true, savedOutputPath = "/tmp/run.log") }
        compose.onNodeWithText("Output truncated").assertExists()
        compose.onNodeWithText("Copy log path").assertExists()
    }
}
