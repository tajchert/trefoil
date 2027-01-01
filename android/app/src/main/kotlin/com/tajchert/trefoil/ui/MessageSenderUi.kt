package com.tajchert.trefoil.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tajchert.trefoil.core.model.MessageOrigin
import com.tajchert.trefoil.core.model.ConversationMessage
import com.tajchert.trefoil.core.model.ThreadSummary
import com.tajchert.trefoil.ui.adaptive.focusRing
import com.tajchert.trefoil.ui.adaptive.handPointer

/** Where a sender's thread is looked up and opened; [open] null means nothing opens. */
internal class MessageSenders(val threads: List<ThreadSummary> = emptyList(), val open: ((String) -> Unit)? = null)

internal val LocalMessageSenders = compositionLocalOf { MessageSenders() }

@Composable
internal fun rememberMessageSenders(threads: List<ThreadSummary>, open: ((String) -> Unit)?): MessageSenders =
    remember(threads, open) { MessageSenders(threads, open) }

internal val UserBubbleShape = RoundedCornerShape(20.dp, 20.dp, 6.dp, 20.dp)

/** Prompts of other agents and scheduled tasks are long and not addressed to the reader, so they start folded. */
internal val MessageOrigin?.folds: Boolean get() = this is MessageOrigin.Agent || this == MessageOrigin.Automation

private val markdownLink = Regex("\\[([^\\]\\n]*)]\\([^)\\n]*\\)")

/** The folded bubble's one line: the first line with words, links by their label. */
internal fun senderSummary(text: String): String =
    text.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().trim().replace(markdownLink, "$1")

/** Above a bubble that is not folded: who it is from, when that is not the user. */
@Composable
internal fun SenderCaption(origin: MessageOrigin?) {
    val label = when (origin) {
        is MessageOrigin.Guest -> origin.name
        MessageOrigin.T3Code -> "Sent by T3 Code"
        else -> return
    }
    Text(label, Modifier.padding(end = 4.dp, bottom = 4.dp), style = TrefoilType.meta.copy(fontSize = 12.sp), color = Tf.colors.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

/** A folded bubble headed by its sender; [body] shows once it is open. Find opens it for a hit inside. */
@Composable
internal fun SenderBubble(message: ConversationMessage, modifier: Modifier = Modifier, initiallyExpanded: Boolean = false, body: @Composable () -> Unit) {
    val c = Tf.colors
    val senders = LocalMessageSenders.current
    val agent = message.origin as? MessageOrigin.Agent
    val thread = agent?.senderThreadId?.let { id -> senders.threads.firstOrNull { it.id == id } }
    val title = if (agent == null) "Automation" else thread?.title?.takeIf { it.isNotBlank() } ?: agent.senderTitle ?: "Agent"
    var expanded by rememberSaveable(message.id) { mutableStateOf(initiallyExpanded) }
    OpenForThreadFind({ it == message.id }) { expanded = true }
    Column(horizontalAlignment = Alignment.End) {
        Surface(modifier, shape = UserBubbleShape, color = c.s2, contentColor = c.text) {
            Column {
                Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).focusRing().handPointer()
                    .clickable(role = Role.Button, onClickLabel = if (expanded) "Collapse message" else "Expand message") { expanded = !expanded }
                    .semantics(mergeDescendants = true) { stateDescription = if (expanded) "Expanded" else "Collapsed" }
                    .padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(if (agent != null) TfIcons.Agents else TfIcons.Clock, null, Modifier.size(16.dp), tint = c.muted)
                    // A long title leaves the summary at least about half of a phone's bubble.
                    Text(title, Modifier.widthIn(max = 150.dp), style = TrefoilType.meta.copy(fontWeight = FontWeight.Medium), color = c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (expanded) Spacer(Modifier.weight(1f))
                    else Text(senderSummary(message.text), Modifier.weight(1f), style = TrefoilType.meta, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Icon(if (expanded) TfIcons.ChevronDown else TfIcons.ChevronRight, null, Modifier.size(14.dp), tint = c.muted)
                }
                if (expanded) body()
            }
        }
        val open = senders.open
        if (expanded && thread != null && open != null) TextButton({ open(thread.id) }) { Text("Open thread", style = TrefoilType.meta) }
    }
}
