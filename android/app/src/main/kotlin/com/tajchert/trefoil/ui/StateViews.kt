package com.tajchert.trefoil.ui

import com.tajchert.trefoil.core.model.ClientState
import com.tajchert.trefoil.core.model.ConversationMessage
import com.tajchert.trefoil.core.model.ThreadHistoryState

/*
 * Narrow views of [ClientState] for the hot screens that sit beside a streaming transcript.
 *
 * Every streamed text delta produces a new ClientState (its `messages` change), so a composable that takes the whole state
 * recomposes on every token even when it reads nothing that changed. These views blank the fields the screen never reads,
 * so two states that differ only in transcript content give equal views: with strong skipping the composer and the thread
 * list then skip such updates. Each view keeps every field its screen reads (audited per screen below); add a field here
 * before a screen starts reading it.
 */

/** Stand-ins for the transcript in [composerView]: the composer only asks whether there is a message, and whether one is the user's. */
private val ComposerUserMarker = listOf(ConversationMessage("composer-view:user", "user", ""))
private val ComposerOtherMarker = listOf(ConversationMessage("composer-view:other", "assistant", ""))

/**
 * The state the composer ([ConversationComposer], ComposerPickers, [QueuedMessagesStrip]) reads. The transcript is reduced to a
 * constant marker that keeps `messages.isNotEmpty()` ([composerMenuContext]) and `messages.any { role == "user" }`
 * ([sideChatsAvailable]); `threads` keeps only the selected thread (the composer looks up no other). Timeline-only fields are
 * blanked. Dictation hints read the transcript, so they take the full latest state instead (see [ConversationComposer]'s
 * `latestState`).
 */
internal fun ClientState.composerView(): ClientState {
    val marker = when {
        messages.isEmpty() -> emptyList()
        messages.any { it.role == "user" } -> ComposerUserMarker
        else -> ComposerOtherMarker
    }
    val selected = threads.filter { it.id == selectedThreadId }
    return copy(
        messages = marker,
        threads = if (selected.size == threads.size) threads else selected,
        activities = emptyList(), requests = emptyList(), attempts = emptyList(), subagents = emptyList(), backgroundWork = emptyList(),
        checkpoints = emptyList(), threadPullRequests = emptyList(), threadHistory = ThreadHistoryState(), inspector = null,
        hostPressure = null, olderSettled = null, familiesRead = null, settlementUndo = null, projectClones = emptyMap(),
    )
}

/**
 * The state the thread list ([ThreadList], its rows, header, actions menu and [ConnectionBanner]) reads: the shell (projects,
 * threads, connection, capabilities). Everything about the selected thread's conversation is blanked, so a streaming reply
 * does not recompose the list.
 */
internal fun ClientState.threadListView(): ClientState = copy(
    messages = emptyList(), activities = emptyList(), requests = emptyList(), runs = emptyList(), attempts = emptyList(),
    promptSuggestion = null, subagents = emptyList(), backgroundWork = emptyList(), queuedMessages = emptyList(), queueHeld = false, runResume = null, forkPoint = null,
    checkpoints = emptyList(), threadPullRequests = emptyList(), threadHistory = ThreadHistoryState(), inspector = null,
    selectedThreadHandoff = null, activeRunId = null, canSteer = false, canStop = false, familiesRead = null, projectClones = emptyMap(), threadError = null,
)
