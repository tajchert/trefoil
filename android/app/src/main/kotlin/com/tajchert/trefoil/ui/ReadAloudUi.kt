package com.tajchert.trefoil.ui

import androidx.activity.compose.LocalActivity
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Stop
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.tajchert.trefoil.readaloud.ReadAloud
import com.tajchert.trefoil.ui.adaptive.TfIconButton

/** What a message row needs to read aloud: which message is being read and how to start or stop it. */
@Immutable
data class ReadAloudUi(val speakingId: String? = null, val onToggle: (id: String, markdown: String) -> Unit = { _, _ -> })

/** The shared read-aloud state; null in previews and screenshot tests, where no speech engine is started. */
@Composable
internal fun rememberReadAloud(): ReadAloudUi? {
    if (LocalInspectionMode.current) return null
    val context = LocalContext.current
    val controller = remember(context.applicationContext) { ReadAloud.get(context) }
    val state by controller.state.collectAsState()
    return remember(state.speakingId, controller) { ReadAloudUi(state.speakingId) { id, markdown -> controller.toggle(id, markdown) } }
}

/**
 * Stops the reading of a message of [threadKey] when the view shows another thread or closes. Rotation keeps it, and so
 * does anything drawn over the conversation (a file preview). [messages] are the ones the view shows.
 */
@Composable
internal fun <T> StopReadingOnLeave(
    threadKey: Any?,
    messages: List<T>,
    id: (T) -> String,
    stop: (matches: (String) -> Boolean) -> Unit = { ReadAloud.existing()?.stopMatching(it) },
) {
    val activity = LocalActivity.current
    // Only the list is kept while the thread streams; its ids are read once, on leaving.
    val shown = remember(threadKey) { arrayOf(messages) }
    SideEffect { if (messages.isNotEmpty()) shown[0] = messages }
    DisposableEffect(threadKey) {
        onDispose {
            if (activity?.isChangingConfigurations != true) {
                val ids = shown[0].mapTo(HashSet(), id)
                stop { it in ids }
            }
        }
    }
}

/** The Read aloud / Stop reading button of an assistant message ([ui] null hides it). */
@Composable
internal fun ReadAloudButton(messageId: String, text: String, ui: ReadAloudUi?, tint: Color) {
    ui ?: return
    val speaking = ui.speakingId == messageId
    if (speaking) TfIconButton(Icons.Default.Stop, "Stop reading", { ui.onToggle(messageId, text) }, iconSize = 15.dp, tint = tint)
    else TfIconButton(Icons.AutoMirrored.Filled.VolumeUp, "Read aloud", { ui.onToggle(messageId, text) }, iconSize = 15.dp, tint = tint)
}
