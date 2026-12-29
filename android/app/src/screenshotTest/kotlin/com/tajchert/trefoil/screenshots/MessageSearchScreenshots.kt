package com.tajchert.trefoil.screenshots

import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.tooling.preview.Preview
import com.android.tools.screenshot.PreviewTest
import com.tajchert.trefoil.core.model.MessageSearchMatch
import com.tajchert.trefoil.core.model.MessageSearchResult
import com.tajchert.trefoil.core.model.MessageSearchSource
import com.tajchert.trefoil.core.model.ThreadSummary
import com.tajchert.trefoil.ui.LocalThreadSearch
import com.tajchert.trefoil.ui.MessageSearchAnswer
import com.tajchert.trefoil.ui.MessageSearchRules
import com.tajchert.trefoil.ui.ThreadList
import com.tajchert.trefoil.ui.ThreadSearchUi

private const val QUERY = "keystore"

private val threads = listOf(
    ThreadSummary("title", "p-trefoil", "Rotate the keystore", latestMessage = "Done, the new key is in place.", updatedAt = ScreenshotFixtures.ago(3)),
    ThreadSummary("message", "p-trefoil", "Release checklist", latestMessage = "Looks good to me.", updatedAt = ScreenshotFixtures.ago(40)),
    ThreadSummary("agent", "p-trefoil", "CI is red on main", latestMessage = "Rerunning now.", updatedAt = ScreenshotFixtures.ago(180)),
)
private val answer = MessageSearchAnswer(null, QUERY, listOf(
    MessageSearchMatch("message", "p-trefoil", MessageSearchSource.User, "Where does the release keystore live?"),
    MessageSearchMatch("agent", "p-trefoil", MessageSearchSource.Assistant, "The job cannot read keystore.properties, so signing fails."),
))

/** Fixed ranges, so the preview does not depend on core's text rules. */
private val rules = MessageSearchRules(searchable = { true }, ranges = { snippet, query ->
    val at = snippet.indexOf(query, ignoreCase = true)
    if (at < 0) emptyList() else listOf(at until at + query.length)
})

@Composable
private fun SearchList(dark: Boolean, seeded: MessageSearchAnswer?, held: List<ThreadSummary> = threads) = PinnedTheme(darkTheme = dark) {
    CompositionLocalProvider(LocalThreadSearch provides ThreadSearchUi(searchMessages = { _, _, _ -> MessageSearchResult(emptyList()) })) {
        ThreadList(ScreenshotFixtures.connectedState(held), select = {}, create = {}, initialQuery = QUERY, initialSearchAnswer = seeded, searchRules = rules)
    }
}

@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 560)
@Composable
fun ThreadList_MessageMatch_Light() = SearchList(false, answer)

@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 560, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun ThreadList_MessageMatch_Dark() = SearchList(true, answer)

/** No title matches and no answer yet: the progress line, not "No matching threads". */
@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 360)
@Composable
fun ThreadList_MessageSearching_Light() = SearchList(false, seeded = null, held = threads.drop(1))

/** A match among older settled threads the shell does not hold is listed under Settled. */
@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 560)
@Composable
fun ThreadList_MessageMatchUnloadedSettled_Light() = SearchList(false, MessageSearchAnswer(null, QUERY,
    listOf(MessageSearchMatch("old", "p-trefoil", MessageSearchSource.Assistant, "I moved the keystore out of the repository.")),
    listOf(ThreadSummary("old", "p-trefoil", "Signing setup", settledOverride = "settled", settledAt = ScreenshotFixtures.ago(12 * 24 * 60), updatedAt = ScreenshotFixtures.ago(12 * 24 * 60))),
), held = threads.take(1))

/** A thread waiting on the user keeps its label beside the excerpt. */
@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 360)
@Composable
fun ThreadList_MessageMatchNeedsYou_Light() = SearchList(false, MessageSearchAnswer(null, QUERY,
    listOf(MessageSearchMatch("needs", "p-trefoil", MessageSearchSource.Assistant, "Sign with the release keystore now?")),
), held = listOf(ThreadSummary("needs", "p-trefoil", "Ship the beta", updatedAt = ScreenshotFixtures.ago(5), pendingRequestKind = "approval")))
