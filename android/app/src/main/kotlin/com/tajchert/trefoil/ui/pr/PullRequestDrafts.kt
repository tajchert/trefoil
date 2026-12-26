package com.tajchert.trefoil.ui.pr

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.tajchert.trefoil.core.model.PendingPrAction
import com.tajchert.trefoil.core.model.PrActionKind
import com.tajchert.trefoil.core.model.PrActionOutcome
import com.tajchert.trefoil.core.model.PullRequestKey

/** The unsent comment of one pull request. It is user content: kept in memory only and never logged. */
@Stable
internal class PrCommentDraft {
    var text by mutableStateOf("")
    private var takenAtMillis: Long? = null

    /**
     * The draft leaves once the session has taken the comment (sending, done, or uncertain: a resend would double-post). A rejected or
     * unsent comment keeps its text so it can be fixed and sent again by the user. One comment clears the draft once: its outcome stays in
     * the panel, and must not clear what the user writes afterwards.
     */
    fun onPending(pending: PendingPrAction?) {
        if (pending?.kind != PrActionKind.Comment || pending.outcome is PrActionOutcome.Rejected) return
        if (pending.startedAtMillis == takenAtMillis) return
        takenAtMillis = pending.startedAtMillis
        text = ""
    }
}

/**
 * Comment drafts by environment and pull request, so one survives a section switch, closing the panel and opening another pull request.
 * Held by the ViewModel; used from the main thread only.
 */
class PullRequestCommentDrafts {
    private val drafts = HashMap<Pair<String?, PullRequestKey>, PrCommentDraft>()

    internal fun of(environmentId: String?, key: PullRequestKey): PrCommentDraft = drafts.getOrPut(environmentId to key) { PrCommentDraft() }
}
