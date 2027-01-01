package com.tajchert.trefoil.ui.issues

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import com.tajchert.trefoil.IssueDetailUiState
import com.tajchert.trefoil.IssueListUiState
import com.tajchert.trefoil.core.model.IssueRef
import com.tajchert.trefoil.core.model.IssueState
import com.tajchert.trefoil.core.model.IssueSummary
import com.tajchert.trefoil.ui.TrefoilTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp")
class IssuePreviewTest {
    @get:Rule val compose = createComposeRule()

    private val ref = IssueRef("p1", "github", "github.com", "acme/widgets", "1")
    private val row = IssueSummary(ref, "github.com", "#1", "Title", "", null, IssueState(true, "Open"), "", "", null, emptyList(), emptyList(), 0, "Widgets")
    private val list = IssueListUiState(environmentId = "env", entries = listOf(row))

    @Test fun theListRowOfTheOpenedIssueStandsInForItsDetail() {
        assertSame(row, issuePreview(list, IssueDetailUiState(environmentId = "env", ref = ref)))
        assertNull(issuePreview(list, IssueDetailUiState(environmentId = "other", ref = ref)))
        assertNull(issuePreview(list, IssueDetailUiState(environmentId = "env", ref = ref.copy(key = "2"))))
        assertNull(issuePreview(list, IssueDetailUiState()))
    }

    @Test fun theListRowsLinkOpensWhileTheDetailLoads() {
        val opened = mutableListOf<String>()
        compose.setContent {
            TrefoilTheme {
                IssueDetailContent(
                    IssueDetailUiState(environmentId = "env", ref = ref, loading = true), IssueDetailActions({}, { opened += it }, {}, {}, {}, {}),
                    preview = row.copy(url = "https://github.com/acme/widgets/issues/1"),
                )
            }
        }
        compose.onNodeWithContentDescription("Open in browser").assertIsEnabled().performClick()
        assertEquals(listOf("https://github.com/acme/widgets/issues/1"), opened)
    }
}
