package com.tajchert.trefoil.ui

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import com.tajchert.trefoil.core.model.ClientState
import com.tajchert.trefoil.core.model.ThreadForkPoint
import com.tajchert.trefoil.core.model.ThreadTarget
import com.tajchert.trefoil.core.model.isProviderNativeSubagentThread
import com.tajchert.trefoil.core.model.workBlocksFork

/** The thread a fork created, and where it was asked for. */
data class ForkCreated(val environmentId: String, val sourceThreadId: String, val threadId: String)

/** `/fork`: whether one is being sent (one at a time) and the last thread it created, until a conversation consumes it. */
/** [left]: the conversation that asked was left before the fork was ready, so its thread is not opened. */
data class ForkState(val inFlight: Boolean = false, val created: ForkCreated? = null, val left: Boolean = false) {
    /** No other fork starts until the last one has ended and its thread was consumed. */
    val busy: Boolean get() = inFlight || created != null
}

/** What the conversation needs to fork its thread; [start] takes the thread and reply as they were shown. Failures are shown as the app's notice. */
data class ForkUi(val state: ForkState = ForkState(), val start: (ThreadTarget, ThreadForkPoint) -> Unit = { _, _ -> }, val consume: () -> Unit = {},
    val leave: () -> Unit = {})

/** Whether the selected thread can be forked now: writable and not at work, with a completed reply to fork from, and not an agent-run child. */
internal fun forkAvailable(state: ClientState, isDraft: Boolean): Boolean =
    !isDraft && state.canWrite && !state.busy && state.forkPoint?.let { !state.workBlocksFork(it) } == true &&
        state.threads.find { it.id == state.selectedThreadId }?.isProviderNativeSubagentThread() != true

/** The fork button of the reply [messageId], the only one a fork can start from; null where nothing can be forked. */
@Immutable
internal data class ForkReply(val messageId: String, val enabled: Boolean, val onFork: () -> Unit)

internal val LocalForkReply = compositionLocalOf<ForkReply?> { null }
