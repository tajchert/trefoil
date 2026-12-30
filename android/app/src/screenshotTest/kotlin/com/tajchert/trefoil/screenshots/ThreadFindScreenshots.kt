package com.tajchert.trefoil.screenshots

import android.content.res.Configuration
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.tooling.preview.Preview
import com.android.tools.screenshot.PreviewTest
import com.tajchert.trefoil.core.model.ClientState
import com.tajchert.trefoil.core.model.ConversationMessage
import com.tajchert.trefoil.core.model.ThreadFindMatch
import com.tajchert.trefoil.core.model.ThreadFindResult
import com.tajchert.trefoil.core.model.ThreadSearchFailure
import com.tajchert.trefoil.core.model.threadFindRanges
import com.tajchert.trefoil.ui.Conversation
import com.tajchert.trefoil.ui.LocalInitialThreadFind
import com.tajchert.trefoil.ui.Tf
import com.tajchert.trefoil.ui.ThreadFindBar
import com.tajchert.trefoil.ui.ThreadFindState
import com.tajchert.trefoil.ui.ThreadFindStatus
import com.tajchert.trefoil.ui.TrefoilApp
import com.tajchert.trefoil.ui.markdownFindBlocks
import com.tajchert.trefoil.ui.userFindBlocks

// Find in the conversation: the bar under the header and the marks in the messages.

private const val NIGHT = Configuration.UI_MODE_NIGHT_YES

/** The answer whose count is what the messages of [state] mark. */
private fun found(state: ClientState, query: String, entryId: String, occurrence: Int): ThreadFindState {
    fun hits(message: ConversationMessage) = (if (message.role == "user") userFindBlocks(message.text) else markdownFindBlocks(message.text)).sumOf { threadFindRanges(it, query).size }
    val index = state.messages.takeWhile { it.id != entryId }.sumOf(::hits) + occurrence
    return ThreadFindState(open = true, query = query, status = ThreadFindStatus.Ready, result = ThreadFindResult(state.messages.sumOf(::hits), index, ThreadFindMatch(entryId, null, occurrence)))
}
private val none = ThreadFindState(open = true, query = "zebra", status = ThreadFindStatus.Ready, result = ThreadFindResult(0, 0, null))
private val failed = ThreadFindState(open = true, query = "theme", status = ThreadFindStatus.Failed, failure = ThreadSearchFailure.Failed)

private val markdown = """
    ## Cache changes

    The **cache** now keeps `cache.lock` between runs, so a second run finds the cache warm.

    - Read the cache first
    - Fall back to the network

    ```kotlin
    val cache = openCache(dir)
    ```

    | Step | Before | Cached |
    |---|---|---|
    | Build | 80 s | 12 s |

    > The cache is safe to delete.
""".trimIndent()

@Composable
private fun Find(find: ThreadFindState, state: ClientState = ConversationFixtures.mixedState()) = PinnedTheme {
    CompositionLocalProvider(LocalInitialThreadFind provides find) { Surface(color = Tf.colors.bg) { Conversation(state, send = {}, interrupt = {}, respond = { _, _, _ -> }) } }
}

private fun markdownState() = ConversationFixtures.mixedState().copy(activities = emptyList(), messages = listOf(
    ConversationMessage("q", "user", "What changed in the cache?", ordinal = 1), ConversationMessage("a", "assistant", markdown, ordinal = 2)))

@PreviewTest @Preview(showBackground = true, widthDp = 390, heightDp = 844)
@Composable fun Find_Matches_Light() = Find(found(ConversationFixtures.mixedState(), "tests", "m4", 0))

@PreviewTest @Preview(showBackground = true, widthDp = 390, heightDp = 844, uiMode = NIGHT)
@Composable fun Find_Matches_Dark() = Find(found(ConversationFixtures.mixedState(), "tests", "m4", 0))

@PreviewTest @Preview(showBackground = true, widthDp = 390, heightDp = 400)
@Composable fun Find_NoMatches_Light() = Find(none)

@PreviewTest @Preview(showBackground = true, widthDp = 390, heightDp = 400)
@Composable fun Find_Failed_Light() = Find(failed)

@PreviewTest @Preview(showBackground = true, widthDp = 390, heightDp = 844)
@Composable fun Find_Markdown_Light() = Find(found(markdownState(), "cache", "a", 2), markdownState())

@PreviewTest @Preview(showBackground = true, widthDp = 390, heightDp = 844, uiMode = NIGHT)
@Composable fun Find_Markdown_Dark() = Find(found(markdownState(), "cache", "a", 2), markdownState())

@PreviewTest @Preview(showBackground = true, widthDp = 390, heightDp = 100)
@Composable fun Find_NotShown_Light() = PinnedTheme {
    Surface(color = Tf.colors.bg) { ThreadFindBar(found(ConversationFixtures.mixedState(), "tests", "m4", 0), {}, {}, {}, {}, hitMissing = true) }
}

@PreviewTest @Preview(showBackground = true, widthDp = 1280, heightDp = 800)
@Composable fun Find_TwoPane_Light() = PinnedClock {
    CompositionLocalProvider(LocalInitialThreadFind provides found(FormFactorFixtures.conversationState(), "preview", "m2", 0)) {
        TrefoilApp(FormFactorFixtures.conversationState(), listOf(ScreenshotFixtures.workstation), { _, _, _ -> }, {}, {}, {}, {}, { _, _, _ -> }, null, {}, {}, {}, {}, {}, {}, {})
    }
}
