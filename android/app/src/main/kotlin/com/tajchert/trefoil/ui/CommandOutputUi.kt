/* Live command output adapted from T3 Code's mobile ThreadCommandOutput and CommandOutputNotice (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.tajchert.trefoil.core.model.ClientState
import com.tajchert.trefoil.core.model.CommandOutput
import com.tajchert.trefoil.core.model.CommandOutputTarget
import com.tajchert.trefoil.core.model.ToolActivity
import com.tajchert.trefoil.core.model.TrefoilClient
import kotlinx.coroutines.flow.Flow

/** Opens [TrefoilClient.commandOutput]; null where there is no client (previews, tests). */
internal val LocalCommandOutputStream = staticCompositionLocalOf<((CommandOutputTarget) -> Flow<CommandOutput>)?> { null }

/** The conversation whose rows may stream command output; null on a server that cannot. */
internal data class CommandOutputConversation(val environmentId: String, val threadId: String) {
    fun target(activity: ToolActivity) = CommandOutputTarget(environmentId, threadId, activity.sourceThreadId ?: threadId, activity.sourceItemId ?: activity.id)
}
internal val LocalCommandOutputConversation = staticCompositionLocalOf<CommandOutputConversation?> { null }

internal fun ClientState.commandOutputConversation(): CommandOutputConversation? =
    if (!commandOutputStreamingSupported) null
    else environment?.id?.let { environmentId -> selectedThreadId?.let { CommandOutputConversation(environmentId, it) } }

/**
 * The live output of [activity] while its expanded detail is composed and the app is in the foreground; null until the
 * first frame, and for anything but a running command. Once the command ended the stream stays only for its last frame,
 * and no longer than until the stored output arrives.
 */
@Composable
internal fun rememberLiveCommandOutput(activity: ToolActivity): State<CommandOutput?> {
    val open = LocalCommandOutputStream.current
    val conversation = LocalCommandOutputConversation.current
    val target = if (activity.kind == "command_execution") conversation?.target(activity) else null
    val live = remember(activity.id) { mutableStateOf<CommandOutput?>(null) }
    val streaming = activity.isRunning || (live.value?.running == true && activity.output.isNullOrBlank())
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    if (open != null && target != null && streaming) LaunchedEffect(open, target, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if (live.value?.running != false) open(target).collect { live.value = it }
        }
    }
    return live
}

/** The live output to show instead of the stored one, which wins once the command has ended. */
internal fun ToolActivity.shownLiveOutput(live: CommandOutput?): CommandOutput? =
    live?.takeIf { isRunning || output.isNullOrBlank() }

/** The provider cut the command's output (T3 `CommandOutputNotice`); [path] is where it saved the whole of it, on its own machine. */
@Composable
internal fun CommandOutputNotice(path: String?) {
    val clipboard = LocalClipboardManager.current
    Row(Modifier.fillMaxWidth().padding(top = if (path == null) 4.dp else 0.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("Output truncated", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = Tf.colors.muted)
        if (path != null) TextButton(onClick = { clipboard.setText(AnnotatedString(path)) }) { Text("Copy log path") }
    }
}

/** Keeps [scroll] at its end as the content grows, unless the user scrolled up. */
@Composable
internal fun FollowScrollEnd(scroll: ScrollState, enabled: Boolean) {
    if (!enabled) return
    LaunchedEffect(scroll) {
        var end = 0
        snapshotFlow { scroll.maxValue }.collect { max ->
            if (max == Int.MAX_VALUE) return@collect
            if (scroll.value >= end - FOLLOW_SLACK_PX && !scroll.isScrollInProgress) scroll.dispatchRawDelta((max - scroll.value).toFloat())
            end = max
        }
    }
}
private const val FOLLOW_SLACK_PX = 24
