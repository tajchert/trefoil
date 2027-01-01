package com.tajchert.trefoil.ui.issues

import com.tajchert.trefoil.IssueDetailUiState
import com.tajchert.trefoil.IssueListUiState
import com.tajchert.trefoil.core.model.IssueRef
import com.tajchert.trefoil.core.model.IssueState
import com.tajchert.trefoil.core.model.IssueSummary
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class IssuePreviewTest {
    private val ref = IssueRef("p1", "github", "github.com", "acme/widgets", "1")
    private val row = IssueSummary(ref, "github.com", "#1", "Title", "", null, IssueState(true, "Open"), "", "", null, emptyList(), emptyList(), 0, "Widgets")
    private val list = IssueListUiState(environmentId = "env", entries = listOf(row))

    @Test fun theListRowOfTheOpenedIssueStandsInForItsDetail() {
        assertSame(row, issuePreview(list, IssueDetailUiState(environmentId = "env", ref = ref)))
        assertNull(issuePreview(list, IssueDetailUiState(environmentId = "other", ref = ref)))
        assertNull(issuePreview(list, IssueDetailUiState(environmentId = "env", ref = ref.copy(key = "2"))))
        assertNull(issuePreview(list, IssueDetailUiState()))
    }
}
