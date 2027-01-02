package com.tajchert.trefoil.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import com.tajchert.trefoil.core.model.*
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Retry under the row of a failed or stopped worktree setup, through the real conversation timeline. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SetupRetryUiTest {
    @get:Rule val compose = createComposeRule()

    private val retry = SetupRetry("t", "r1", "T1")
    private val failed = ToolActivity("e1", "Setup failed", kind = "error", status = "failed", runId = "r1", failure = "branch exists", setupRetry = retry)
    private val base = ClientState(environment = SavedEnvironment("env", "Env", "https://e.test", "t"), connection = ConnectionStatus.Connected, selectedThreadId = "t",
        canWrite = true, canWriteThreads = true, threads = listOf(ThreadSummary("t", "p", "Thread")), messages = listOf(ConversationMessage("u1", "user", "Hello", runId = "r1")), activities = listOf(failed))
    private var state by mutableStateOf(base)
    private var sent by mutableStateOf(emptySet<String>())
    private val taps = mutableListOf<Pair<String, SetupRetry>>()

    private fun show() = compose.setContent {
        CompositionLocalProvider(LocalSetupRetry provides setupRetryUi(state, sent) { environment, retry -> taps += environment to retry }) {
            MaterialTheme { Conversation(state, {}, {}, { _, _, _ -> }) }
        }
    }
    private fun count(expected: Int) = compose.onAllNodesWithContentDescription("Retry setup").assertCountEquals(expected)
    private fun button() = compose.onNodeWithContentDescription("Retry setup")

    @Test fun retryLocksOnceSentUntilAnotherAttemptStops() {
        show()
        button().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf("env" to retry), taps); sent = setOf(setupRetryKey("env", retry)) }
        button().assertIsNotEnabled()
        compose.runOnIdle { state = base.copy(activities = listOf(failed.copy(setupRetry = retry.copy(stoppedAt = "T2")))) }
        button().assertIsEnabled()
    }

    @Test fun aStoppedSetupOffersRetryUnderItsInterruptRow() {
        state = base.copy(activities = listOf(ToolActivity("s1", "Interrupted", kind = "run_interrupt_result", status = "completed", runId = "r1", setupRetry = retry)))
        show()
        button().assertIsEnabled()
    }

    @Test fun retryIsAbsentOfflineWithoutWriteAccessAndInAnotherThread() {
        show()
        for (hidden in listOf(base.copy(connection = ConnectionStatus.Error, canWrite = false), base.copy(canWriteThreads = false, canWrite = false),
            base.copy(activities = listOf(failed.copy(setupRetry = null))), base.copy(activities = listOf(failed.copy(setupRetry = retry.copy(threadId = "child")))))) {
            compose.runOnIdle { state = hidden }
            count(0)
        }
        compose.runOnIdle { state = base.copy(canWrite = false) }
        button().assertIsNotEnabled()
    }
}
