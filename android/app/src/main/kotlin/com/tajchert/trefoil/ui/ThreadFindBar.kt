package com.tajchert.trefoil.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tajchert.trefoil.ui.adaptive.TfIconButton
import com.tajchert.trefoil.core.model.THREAD_SEARCH_QUERY_MAX
import com.tajchert.trefoil.core.model.ThreadSearchFailure

/** "3/12", "0/0" without a hit, nothing before the first answer. */
internal fun threadFindCount(state: ThreadFindState): String? {
    val result = state.result ?: return null
    return if (result.totalMatches <= 0) "0/0" else "${result.activeIndex + 1}/${result.totalMatches}"
}

/** Find under the conversation header. [loadingHit]: older messages are being loaded for the current hit; [hitFailed]: that failed; [hitMissing]: they do not hold it. */
@Composable
internal fun ThreadFindBar(
    state: ThreadFindState, onQuery: (String) -> Unit, onStep: (Int) -> Unit, onRetry: () -> Unit, onClose: () -> Unit,
    loadingHit: Boolean = false, hitFailed: Boolean = false, hitMissing: Boolean = false,
) {
    val c = Tf.colors
    val focus = remember { FocusRequester() }
    var field by remember { mutableStateOf(TextFieldValue(state.query)) }
    if (field.text != state.query) field = TextFieldValue(state.query, TextRange(state.query.length))
    LaunchedEffect(state.focusRequests) {
        if (state.focusRequests == 0) return@LaunchedEffect
        // After the frame that closes the menu this may have been opened from.
        withFrameNanos { }
        field = field.copy(selection = TextRange(0, field.text.length))
        runCatching { focus.requestFocus() }
    }
    BackHandler(onBack = onClose)
    val spoken = state.result?.let { if (it.totalMatches <= 0) "No matches" else "Match ${it.activeIndex + 1} of ${it.totalMatches}" }
    // Said for a new search or a step only: a reply that streams changes the count again and again.
    val said = remember { intArrayOf(state.navigation) }
    val announces = remember(spoken, state.navigation) { (said[0] != state.navigation).also { said[0] = state.navigation } }
    Column(Modifier.fillMaxWidth().testTag("thread-find")) {
        ReadingDock(phoneHorizontal = 8.dp, top = 4.dp, bottom = 4.dp) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).height(48.dp).background(c.s2, RoundedCornerShape(24.dp)).padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    BasicTextField(field, { next ->
                        val limited = if (next.text.length > THREAD_SEARCH_QUERY_MAX) TextFieldValue(next.text.take(THREAD_SEARCH_QUERY_MAX), TextRange(THREAD_SEARCH_QUERY_MAX)) else next
                        field = limited
                        onQuery(limited.text)
                    }, Modifier.weight(1f).focusRequester(focus).semantics { contentDescription = "Find in thread" }.onPreviewKeyEvent { event ->
                        when (event.key) {
                            Key.Enter, Key.NumPadEnter -> { if (event.type == KeyEventType.KeyDown) onStep(if (event.isShiftPressed) -1 else 1); true }
                            Key.Escape -> { if (event.type == KeyEventType.KeyDown) onClose(); true }
                            else -> false
                        }
                    }, singleLine = true, textStyle = TrefoilType.preview.copy(color = c.text, fontSize = 15.sp), cursorBrush = SolidColor(c.accent),
                        // Search stays on the keyboard and goes to the next hit.
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { onStep(1) }),
                        decorationBox = { inner ->
                            Box(contentAlignment = Alignment.CenterStart) {
                                if (field.text.isEmpty()) Text("Find in thread", style = TrefoilType.preview.copy(fontSize = 15.sp), color = c.muted, maxLines = 1)
                                inner()
                            }
                        })
                    val count = threadFindCount(state)
                    if (loadingHit || (state.status == ThreadFindStatus.Loading && count == null)) WorkingSpinner(size = 14.dp)
                    if (count != null && spoken != null) Text(count, Modifier.semantics { contentDescription = spoken; if (announces) liveRegion = LiveRegionMode.Polite },
                        style = TrefoilType.meta, color = c.muted, maxLines = 1)
                }
                TfIconButton(TfIcons.ChevronUp, "Previous match", { onStep(-1) }, Modifier.size(48.dp), enabled = state.canStep, iconSize = 20.dp)
                TfIconButton(TfIcons.ChevronDown, "Next match", { onStep(1) }, Modifier.size(48.dp), enabled = state.canStep, iconSize = 20.dp)
                TfIconButton(TfIcons.Close, "Close find", onClose, Modifier.size(48.dp), iconSize = 20.dp)
            }
            val error = when {
                state.status == ThreadFindStatus.Failed -> if (state.failure == ThreadSearchFailure.Offline) "Disconnected" else "Search failed"
                hitFailed -> "Couldn't load this match"
                else -> null
            }
            if (error != null) Row(Modifier.fillMaxWidth().padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(error, Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }, style = TrefoilType.meta, color = c.red)
                TextButton(onClick = onRetry) { Text("Retry") }
            } else if (hitMissing) Text("Match not shown", Modifier.padding(start = 16.dp, top = 4.dp, bottom = 8.dp).semantics { liveRegion = LiveRegionMode.Polite }, style = TrefoilType.meta, color = c.muted)
        }
        HorizontalDivider(color = c.line)
    }
}
