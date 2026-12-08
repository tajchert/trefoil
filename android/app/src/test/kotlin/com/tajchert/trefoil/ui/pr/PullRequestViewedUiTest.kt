package com.tajchert.trefoil.ui.pr

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.viewModelScope
import com.tajchert.trefoil.TrefoilViewModel
import com.tajchert.trefoil.core.model.ClientState
import com.tajchert.trefoil.core.model.ConnectionStatus
import com.tajchert.trefoil.core.model.DiffChange
import com.tajchert.trefoil.core.model.DiffDocument
import com.tajchert.trefoil.core.model.DiffFile
import com.tajchert.trefoil.core.model.DiffLineKind
import com.tajchert.trefoil.core.model.DiffRow
import com.tajchert.trefoil.core.model.PrDetail
import com.tajchert.trefoil.core.model.PrDiffPage
import com.tajchert.trefoil.core.model.PrFilesViewed
import com.tajchert.trefoil.core.model.PrPanelState
import com.tajchert.trefoil.core.model.PrState
import com.tajchert.trefoil.core.model.PullRequestKey
import com.tajchert.trefoil.core.model.ThreadPullRequest
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PullRequestViewedUiTest {
    @get:Rule val compose = createComposeRule()

    private fun twoFilesDoc(): DiffDocument = appendDiffPage(
        DiffDocument(
            files = listOf(DiffFile(0, "src/Viewed.kt", change = DiffChange.Modified, additions = 1, deletions = 0, firstRowIndex = 0, endRowIndex = 2)),
            rows = listOf(DiffRow.FileHeader(0, 0), DiffRow.Line(1, 0, DiffLineKind.Add, null, 1, "val viewed = 1")),
        ),
        DiffDocument(
            files = listOf(DiffFile(0, "src/Changed.kt", change = DiffChange.Modified, additions = 1, deletions = 0, firstRowIndex = 0, endRowIndex = 2)),
            rows = listOf(DiffRow.FileHeader(0, 0), DiffRow.Line(1, 0, DiffLineKind.Add, null, 1, "val changed = 2")),
        ),
    )

    @Test fun capabilityAbsentHidesViewedControlsEvenIfHideViewedIsTrue() {
        val files = PrFilesState(document = twoFilesDoc(), started = true)
        compose.setContent {
            MaterialTheme {
                PullRequestFiles(
                    files = files, live = true, available = true, wrap = false, onWrapChange = {}, onLoadMore = {}, onRetry = {},
                    viewed = PrViewedState(supported = false), hideViewed = true,
                )
            }
        }
        compose.onNodeWithText("Hide viewed").assertDoesNotExist()
        compose.onNodeWithText("src/Viewed.kt").assertIsDisplayed()
        compose.onNodeWithText("src/Changed.kt").assertIsDisplayed()
    }

    @Test fun failedInitialReadKeepsControlsHiddenAndShowsNotice() {
        val files = PrFilesState(document = twoFilesDoc(), started = true)
        compose.setContent {
            MaterialTheme {
                PullRequestFiles(
                    files = files, live = true, available = true, wrap = false, onWrapChange = {}, onLoadMore = {}, onRetry = {},
                    viewed = PrViewedState(supported = true, loaded = false, error = PR_VIEWED_READ_ERROR), hideViewed = true,
                )
            }
        }
        compose.onNodeWithText("Hide viewed").assertDoesNotExist()
        compose.onNodeWithText(PR_VIEWED_READ_ERROR).assertIsDisplayed()
        compose.onNodeWithText("src/Viewed.kt").assertIsDisplayed()
    }

    @Test fun hideViewedHidesViewedFilesKeepsDismissedAndKeepsNewlyMarkedUntilReset() {
        val files = PrFilesState(document = twoFilesDoc(), started = true)
        val viewed = mutableStateOf(
            PrViewedState(supported = true, loaded = true, viewed = setOf("src/Viewed.kt"), dismissed = setOf("src/Changed.kt")),
        )
        val hideViewed = mutableStateOf(true)
        compose.setContent {
            MaterialTheme {
                PullRequestFiles(
                    files = files, live = true, available = true, wrap = false, onWrapChange = {}, onLoadMore = {}, onRetry = {},
                    viewed = viewed.value, hideViewed = hideViewed.value,
                    onHideViewedChange = { hideViewed.value = it },
                    onToggleViewed = { path ->
                        val next = if (viewed.value.isViewed(path)) viewed.value.viewed - path else viewed.value.viewed + path
                        viewed.value = viewed.value.copy(viewed = next, dismissed = viewed.value.dismissed - path)
                    },
                )
            }
        }

        // Viewed file is hidden; dismissed (changed since viewed) file stays visible.
        compose.onNodeWithText("1 of 2 viewed · 1 hidden").assertIsDisplayed()
        compose.onNodeWithText("val viewed = 1").assertDoesNotExist()
        compose.onNodeWithText("val changed = 2").assertIsDisplayed()

        // Open checklist: dismissed file shows "Changed"; marking it viewed while hiding keeps it on screen.
        compose.onNodeWithText("Mark files").performClick()
        compose.onNodeWithText("Changed").assertIsDisplayed()
        compose.onNode(hasStateDescription("Changed since viewed")).performClick()
        compose.onNodeWithText("2 of 2 viewed · 1 hidden").assertIsDisplayed()
        compose.onNodeWithText("val changed = 2").assertIsDisplayed()

        // Turning Hide viewed off and back on clears the kept-on-screen override and hides both files.
        compose.onNodeWithText("Hide viewed").performClick()
        compose.onNodeWithText("val viewed = 1").assertIsDisplayed()
        compose.onNodeWithText("Hide viewed").performClick()
        compose.onNodeWithText("2 of 2 viewed · 2 hidden").assertIsDisplayed()
        compose.onNodeWithText("val changed = 2").assertDoesNotExist()
        compose.onNodeWithText("All files viewed").assertIsDisplayed()
        compose.onNodeWithText("Show viewed files").assertIsDisplayed()
    }

    @Test fun allLoadedFilesHiddenShowsEmptyStateWithActionAndHandlesMorePages() {
        val nextCursor = mutableStateOf<String?>("page-2")
        val hideViewed = mutableStateOf(true)
        val doc = twoFilesDoc()
        val viewed = PrViewedState(supported = true, loaded = true, viewed = setOf("src/Viewed.kt", "src/Changed.kt"))
        compose.setContent {
            MaterialTheme {
                PullRequestFiles(
                    files = PrFilesState(document = doc, nextCursor = nextCursor.value, started = true),
                    live = true, available = true, wrap = false, onWrapChange = {}, onLoadMore = {}, onRetry = {},
                    viewed = viewed, hideViewed = hideViewed.value, onHideViewedChange = { hideViewed.value = it },
                )
            }
        }
        compose.onNodeWithText("No unviewed files loaded yet").assertIsDisplayed()
        compose.onNodeWithText("Load more files").assertIsDisplayed()
        compose.onNodeWithText("Show viewed files").performClick()
        assertEquals(false, hideViewed.value)
        compose.onNodeWithText("src/Viewed.kt").assertIsDisplayed()

        compose.runOnIdle {
            nextCursor.value = null
            hideViewed.value = true
        }
        compose.onNodeWithText("All files viewed").assertIsDisplayed()
        compose.onNodeWithText("Show viewed files").assertIsDisplayed()
    }

    @Test fun panelRespectsHideViewedOnlyWhenCapabilityIsPresent() {
        val key = PullRequestKey("p", "github.com", "demo/repo", 7)
        val link = ThreadPullRequest(key, "https://example.test/pr/7", "created")
        val withoutCap = PrDetail(
            title = "PR", url = "https://example.test/pr/7", state = PrState.Open, isDraft = false,
            headRef = "feat", baseRef = "main", canViewDiff = true, viewedFilesStore = null,
        )
        val withCap = withoutCap.copy(viewedFilesStore = "host")
        val detail = mutableStateOf(withoutCap)
        val hideViewed = mutableStateOf(true)
        val env = mutableStateOf(
            PrPanelEnv(
                live = true, nowMillis = 0L, actions = PrActionsModel(),
                files = PrFilesState(document = twoFilesDoc(), started = true),
                viewed = PrViewedState(supported = false, loaded = false),
                hideViewed = false,
            ),
        )
        compose.setContent {
            MaterialTheme {
                val panel = PrPanelState(snapshot = link.snapshot, detail = detail.value, answered = true)
                PullRequestPanelContent(
                    link = link, panel = panel, env = env.value, section = PrSection.Files, onSection = {},
                    handlers = PrActionHandlers({ _, _ -> }, {}), onLoadMore = {}, onRetryFiles = {},
                    onHideViewedChange = { hideViewed.value = it },
                )
            }
        }
        compose.onNodeWithText("Hide viewed").assertDoesNotExist()
        compose.runOnIdle {
            detail.value = withCap
            env.value = PrPanelEnv(
                live = true, nowMillis = 0L, actions = PrActionsModel(),
                files = PrFilesState(document = twoFilesDoc(), started = true),
                viewed = PrViewedState(supported = true, loaded = true, viewed = setOf("src/Viewed.kt")),
                hideViewed = hideViewed.value,
            )
        }
        compose.onNodeWithText("Hide viewed").assertIsSelected()
        compose.onNodeWithText("src/Viewed.kt").assertDoesNotExist()
        compose.onNodeWithText("src/Changed.kt").assertIsDisplayed()
        compose.onNodeWithText("Hide viewed").performClick()
        assertEquals(false, hideViewed.value)
        compose.runOnIdle { env.value = PrPanelEnv(true, 0L, PrActionsModel(), env.value.files, env.value.viewed, hideViewed = false) }
        compose.onNodeWithText("Hide viewed").assertIsNotSelected()
        compose.onNodeWithText("src/Viewed.kt").assertIsDisplayed()
    }

    @Test fun hideViewedFilesPreferencePersistsInSharedPreferences() {
        val app = RuntimeEnvironment.getApplication()
        val first = TrefoilViewModel(app)
        try {
            assertFalse(first.hideViewedFiles.value)
            first.setHideViewedFiles(true)
            assertTrue(first.hideViewedFiles.value)
        } finally {
            first.viewModelScope.cancel()
        }
        val second = TrefoilViewModel(app)
        try {
            assertTrue(second.hideViewedFiles.value)
            second.setHideViewedFiles(false)
        } finally {
            second.viewModelScope.cancel()
        }
    }

    @Test fun cappedDiffWithDocumentNoticeShowsEmptyStateAndOmitsLoadMoreWhenRowCapHit() {
        val base = twoFilesDoc()
        val cappedDoc = base.copy(
            rows = listOf(DiffRow.Notice(99L, -1, "Only the first rows are shown.")) + base.rows,
            rowCapHit = true,
        )
        val viewed = PrViewedState(supported = true, loaded = true, viewed = setOf("src/Viewed.kt", "src/Changed.kt"))
        compose.setContent {
            MaterialTheme {
                PullRequestFiles(
                    files = PrFilesState(document = cappedDoc, nextCursor = "page-2", started = true, rowCapHit = true),
                    live = true, available = true, wrap = false, onWrapChange = {}, onLoadMore = {}, onRetry = {},
                    viewed = viewed, hideViewed = true,
                )
            }
        }
        compose.onNodeWithText("All files viewed").assertIsDisplayed()
        compose.onNodeWithText("Show viewed files").assertIsDisplayed()
        compose.onNodeWithText("No unviewed files loaded yet").assertDoesNotExist()
        compose.onNodeWithText("Load more files").assertDoesNotExist()
    }

    @Test fun togglingHideViewedInPanelPreservesActionErrorWithoutRecreatingUi() {
        val key = PullRequestKey("p", "github.com", "demo/repo", 7)
        val link = ThreadPullRequest(key, "https://example.test/pr/7", "created")
        val detail = PrDetail(
            title = "PR", url = "https://example.test/pr/7", state = PrState.Open, isDraft = false,
            headRef = "feat", baseRef = "main", canViewDiff = true, viewedFilesStore = "host",
        )
        val panelFlow = MutableStateFlow(PrPanelState(snapshot = link.snapshot, detail = detail, answered = true))
        val errorsFlow = MutableStateFlow(mapOf(key to "Merge rejected"))
        val hideViewedFlow = MutableStateFlow(false)
        var dismissed = 0
        val ui = PullRequestUi(
            panel = { panelFlow },
            loadDiff = { _, _ -> PrDiffPage(twoFilesDoc(), nextCursor = null, truncated = false) },
            errors = errorsFlow,
            dismissError = { dismissed++ },
            loadFilesViewed = { PrFilesViewed(setOf("src/Viewed.kt")) },
            hideViewed = hideViewedFlow,
            onHideViewedChange = { hideViewedFlow.value = it },
        )
        val client = ClientState(
            connection = ConnectionStatus.Connected, canWrite = true, canWriteSourceControl = true,
            pullRequestsSupported = true, threadPullRequests = listOf(link), selectedThreadId = "t1",
        )
        compose.setContent {
            MaterialTheme { PullRequestPanel(state = client, ui = ui, onClose = null) }
        }
        compose.onNodeWithText("Files").performClick()
        compose.onNodeWithText("Hide viewed").performClick()
        compose.waitForIdle()
        assertEquals(0, dismissed)
        compose.onNodeWithText("src/Viewed.kt").assertDoesNotExist()
        compose.onNodeWithText("src/Changed.kt").assertIsDisplayed()
        compose.onNodeWithText("Actions").performClick()
        compose.onNodeWithText("Merge rejected").assertIsDisplayed()
    }
}
