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
internal class PrCommentDraft(private val onText: (PrCommentDraft) -> Unit = {}) {
    private var value by mutableStateOf("")
    private var takenAtMillis: Long? = null

    var text: String
        get() = value
        set(new) {
            value = new
            onText(this)
        }

    /**
     * The draft leaves only once the comment is known to be posted. While it is sending, and after a rejected, unsent or uncertain
     * outcome, the text stays so the user can fix it or send it again; nothing here ever sends. One comment clears the draft once: its
     * outcome stays in the panel, and must not clear what the user writes afterwards.
     */
    fun onPending(pending: PendingPrAction?) {
        if (pending?.kind != PrActionKind.Comment || pending.outcome != PrActionOutcome.Done) return
        if (pending.startedAtMillis == takenAtMillis) return
        takenAtMillis = pending.startedAtMillis
        text = ""
    }
}

/**
 * Comment drafts by environment and pull request, so one survives a section switch, closing the panel and opening another pull request.
 * Only drafts with text are kept. Held by the ViewModel; used from the main thread only.
 */
class PullRequestCommentDrafts {
    private val drafts = HashMap<Pair<String?, PullRequestKey>, PrCommentDraft>()

    internal fun of(environmentId: String?, key: PullRequestKey): PrCommentDraft {
        val id = environmentId to key
        return drafts[id] ?: PrCommentDraft { if (it.text.isEmpty()) drafts.remove(id) else drafts[id] = it }
    }

    /** Drops a forgotten machine's drafts. */
    internal fun forget(environmentId: String) {
        drafts.keys.removeAll { it.first == environmentId }
    }
}
