package com.tajchert.trefoil.ui.pr

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performTextInput
import com.tajchert.trefoil.core.model.PendingPrAction
import com.tajchert.trefoil.core.model.PrActionKind
import com.tajchert.trefoil.core.model.PrActionOutcome
import com.tajchert.trefoil.core.model.PrDetail
import com.tajchert.trefoil.core.model.PrPanelState
import com.tajchert.trefoil.core.model.PrState
import com.tajchert.trefoil.core.model.PullRequestKey
import com.tajchert.trefoil.core.model.ThreadPullRequest
import com.tajchert.trefoil.core.session.PullRequestActions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PullRequestCommentDraftUiTest {
    @get:Rule val compose = createComposeRule()

    private val drafts = PullRequestCommentDrafts()
    private var section by mutableStateOf(PrSection.Actions)
    private var number by mutableStateOf(1)
    private var shown by mutableStateOf(true)
    private var pending by mutableStateOf<PendingPrAction?>(null)
    private var sends = 0

    private fun key(number: Int) = PullRequestKey("p", "github.com", "o/r", number)
    private fun text(number: Int = 1, environment: String = "env") = drafts.of(environment, key(number)).text

    private fun setPanel() = compose.setContent {
        MaterialTheme {
            val link = ThreadPullRequest(key(number), "https://github.com/o/r/pull/$number", "manual")
            val detail = PrDetail("Title", link.url, PrState.Open, false, "feat", "main", canComment = true)
            if (shown) PullRequestPanelContent(
                link = link, panel = PrPanelState(detail = detail, pendingAction = pending, answered = true),
                env = PrPanelEnv(true, 0, PrActionsModel(comment = true), PrFilesState()),
                section = section, onSection = {}, handlers = PrActionHandlers({ _, _ -> }, { sends++ }), onLoadMore = {}, onRetryFiles = {},
                commentDraft = drafts.of("env", key(number)),
            )
        }
    }

    private fun type(value: String) {
        compose.onNode(hasSetTextAction()).performTextInput(value)
        compose.waitForIdle()
    }

    private fun <T> change(block: () -> T) {
        compose.runOnIdle { block() }
        compose.waitForIdle()
    }

    @Test fun draftSurvivesSectionSwitchLeavingAndAnotherPullRequest() {
        setPanel()
        type("Looks good")
        change { section = PrSection.Checks }
        change { section = PrSection.Actions }
        compose.onNode(hasSetTextAction()).assert(hasText("Looks good"))
        change { shown = false }
        change { shown = true }
        compose.onNode(hasSetTextAction()).assert(hasText("Looks good"))
        change { number = 2 }
        compose.onNode(hasSetTextAction()).assert(hasText("Looks good").not())
        change { number = 1 }
        assertEquals("Looks good", text())
        assertEquals("", text(environment = "other"))
    }

    private fun comment(startedAtMillis: Long, outcome: PrActionOutcome) =
        change { pending = PendingPrAction(PrActionKind.Comment, startedAtMillis, outcome) }

    @Test fun onlyAPostedCommentClearsItsDraftAndOnlyOnce() {
        setPanel()
        type("Refused")
        comment(1, PrActionOutcome.Sending)
        assertEquals("Refused", text())
        comment(1, PrActionOutcome.Rejected("no"))
        assertEquals("Refused", text())
        comment(2, PrActionOutcome.Sending)
        comment(2, PrActionOutcome.Rejected(PullRequestActions.COMMENT_MAY_HAVE_POSTED))
        assertEquals("Refused", text())
        change { pending = null } // not sent
        assertEquals("Refused", text())
        comment(3, PrActionOutcome.Sending)
        comment(3, PrActionOutcome.Done)
        assertEquals("", text())
        type("Next one")
        // The sent comment's outcome stays in the panel; coming back to it must not clear the new text.
        change { section = PrSection.Checks }
        change { section = PrSection.Actions }
        assertEquals("Next one", text())
        assertEquals("keeping a draft never sends it", 0, sends)
    }

    @Test fun onlyDraftsWithTextAreKeptAndAForgottenMachinesAreDropped() {
        val empty = drafts.of("env", key(1))
        assertNotSame(empty, drafts.of("env", key(1)))
        empty.text = "a"
        assertSame(empty, drafts.of("env", key(1)))
        empty.text = ""
        assertNotSame(empty, drafts.of("env", key(1)))
        // The composer still holds the dropped draft: typing again keeps it.
        empty.text = "b"
        drafts.of("other", key(1)).text = "c"
        drafts.forget("env")
        assertEquals("", text())
        assertEquals("c", text(environment = "other"))
    }
}
