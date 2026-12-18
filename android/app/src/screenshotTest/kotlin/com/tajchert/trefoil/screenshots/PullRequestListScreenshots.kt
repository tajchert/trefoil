package com.tajchert.trefoil.screenshots

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import com.android.tools.screenshot.PreviewTest
import com.tajchert.trefoil.core.model.PrActor
import com.tajchert.trefoil.core.model.PrBrowseFailure
import com.tajchert.trefoil.core.model.PrChecksState
import com.tajchert.trefoil.core.model.PrLink
import com.tajchert.trefoil.core.model.PrListEntry
import com.tajchert.trefoil.core.model.PrListProjectError
import com.tajchert.trefoil.core.model.PrListProvider
import com.tajchert.trefoil.core.model.PrListQuery
import com.tajchert.trefoil.core.model.PrListState
import com.tajchert.trefoil.core.model.PrMergeability
import com.tajchert.trefoil.core.model.PrReviewDecision
import com.tajchert.trefoil.core.model.PrState
import com.tajchert.trefoil.core.model.Project
import com.tajchert.trefoil.core.model.PullRequestKey
import com.tajchert.trefoil.ui.LocalFixedClock
import com.tajchert.trefoil.ui.Tf
import com.tajchert.trefoil.ui.pr.PrListUiState
import com.tajchert.trefoil.ui.pr.PullRequestListController
import com.tajchert.trefoil.ui.pr.PullRequestListScreen

/** Synthetic pull request list (fake repositories, people and titles). */
private object PrListFixtures {
    /** 2026-12-15T10:00:00Z, so the rows read "5 min ago", "3 hours ago", "1 day ago". */
    const val NOW = 1_797_328_800_000L
    private fun entry(number: Int, title: String, updatedAt: String, repository: String = "demo/greeter", state: PrState = PrState.Open, draft: Boolean = false,
        checks: PrChecksState? = null, review: PrReviewDecision? = null, requested: Boolean = false) = PrListEntry(
        key = PullRequestKey("project-1", "github.com", repository, number), projectTitle = "Greeter", url = "https://github.com/$repository/pull/$number",
        title = title, author = PrActor("octo-demo"), headRef = "feature/$number", baseRef = "main", state = state, isDraft = draft,
        mergeability = PrMergeability.Mergeable, createdAt = "2026-11-01T00:00:00Z", updatedAt = updatedAt, viewerReviewRequested = requested,
        labels = emptyList(), reviewDecision = review, checksState = checks,
    )

    val entries = listOf(
        entry(42, "Add a friendlier greeting", "2026-12-15T09:55:00Z", checks = PrChecksState.Passing, review = PrReviewDecision.Approved),
        entry(41, "Fix the crash when the name is empty", "2026-12-15T07:00:00Z", checks = PrChecksState.Failing, requested = true),
        entry(40, "Draft: rework the greeting templates", "2026-12-14T12:00:00Z", draft = true, checks = PrChecksState.Pending),
        entry(12, "Bump the build tools", "2026-12-10T12:00:00Z", repository = "demo/tools", review = PrReviewDecision.ReviewRequired),
    )

    val projects = listOf(Project("project-1", "Greeter"), Project("project-2", "Tools"))
    val loaded = PrListUiState(entries = entries, loaded = true)
}

@Composable
private fun ListShot(list: PrListUiState, dark: Boolean = false, connected: Boolean = true) {
    PinnedTheme(darkTheme = dark) {
        CompositionLocalProvider(LocalFixedClock provides PrListFixtures.NOW) {
            Column(Modifier.fillMaxSize().background(Tf.colors.bg)) {
                PullRequestListScreen(
                    list = list, projects = PrListFixtures.projects, connected = connected, onClose = {}, onRefresh = {}, onSearch = {}, onState = {},
                    onInvolvement = {}, onProject = {}, onOpen = {}, onOpenLink = {}, onLoadMore = {}, onRetryMore = {},
                )
            }
        }
    }
}

@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 720)
@Composable
fun PullRequestList_Light() { ListShot(PrListFixtures.loaded.copy(nextCursors = mapOf("github.com" to "c2"))) }

@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 720, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun PullRequestList_Dark() { ListShot(PrListFixtures.loaded, dark = true) }

/** Another project failed: its note sits above the rows of the projects that answered. */
@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 560)
@Composable
fun PullRequestList_ProjectError_Light() {
    ListShot(PrListFixtures.loaded.copy(errors = listOf(PrListProjectError("project-2", "Tools", "The GitHub CLI is not signed in.")), truncated = true))
}

/** A pasted pull request link: the "Open pull request" row sits under the search field. */
@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 480)
@Composable
fun PullRequestList_PastedLink_Light() {
    ListShot(
        PrListFixtures.loaded.copy(text = "https://github.com/demo/greeter/pull/42", pastedLink = PrLink("github.com", "demo/greeter", 42)),
    )
}

@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 400)
@Composable
fun PullRequestList_LinkError_Light() {
    ListShot(
        PrListFixtures.loaded.copy(
            text = "https://gitlab.com/g/r/-/merge_requests/3", pastedLink = PrLink("gitlab.com", "g/r", 3),
            linkError = PullRequestListController.linkFailureText(PrBrowseFailure.NoProject),
        ),
    )
}

@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 400)
@Composable
fun PullRequestList_Empty_Light() {
    ListShot(PrListUiState(query = PrListQuery(state = PrListState.Merged, search = "nothing"), text = "nothing", loaded = true))
}

/** No host could answer: what each one needs sits under the message. */
@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 480)
@Composable
fun PullRequestList_Unavailable_Light() {
    ListShot(
        PrListUiState(
            failure = PrBrowseFailure.Unavailable, failureMessage = PullRequestListController.failureText(PrBrowseFailure.Unavailable),
            providers = listOf(PrListProvider("github.com", "github", emptyList(), false, "Run `gh auth login` on this machine.")),
            errors = listOf(PrListProjectError("project-1", "Greeter", "demo/greeter could not be read.")),
        ),
    )
}

@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 400, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun PullRequestList_Offline_Dark() {
    ListShot(
        PrListUiState(failure = PrBrowseFailure.Offline, failureMessage = PullRequestListController.failureText(PrBrowseFailure.Offline)),
        dark = true, connected = false,
    )
}
