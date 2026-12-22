package com.tajchert.trefoil.ui

import com.tajchert.trefoil.core.session.ComposerDraftKey
import com.tajchert.trefoil.core.session.ComposerDraftStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Typed answers an option replaced before the stored drafts loaded, per draft. The composer of that draft takes them once the
 * drafts are loaded; when it is gone by then they are appended to the stored draft here. An answer that does not fit stays for
 * the composer's next visit, which says so. Memory only; main thread only.
 */
class WaitingAnswers(private val store: ComposerDraftStore, private val scope: CoroutineScope) {
    private val waiting = HashMap<ComposerDraftKey, List<String>>()
    private val shown = HashMap<ComposerDraftKey, Int>()

    internal fun add(key: ComposerDraftKey, answers: List<String>) { waiting[key] = waiting[key].orEmpty() + answers }
    internal fun take(key: ComposerDraftKey): List<String> = waiting.remove(key).orEmpty()
    internal fun show(key: ComposerDraftKey) { shown[key] = (shown[key] ?: 0) + 1 }

    /** The composer of [key] left. With [store] its answers go into the stored draft once that is loaded, unless it came back. */
    internal fun leave(key: ComposerDraftKey, store: Boolean) {
        val left = (shown[key] ?: 0) - 1
        if (left > 0) shown[key] = left else shown.remove(key)
        if (store && key in waiting) scope.launch {
            this@WaitingAnswers.store.awaitLoaded()
            if (key in shown) return@launch
            val next = appendUnsentAnswers(this@WaitingAnswers.store.get(key)?.text.orEmpty(), waiting[key] ?: return@launch)
            if (next.length > ComposerDraftStore.MAX_TEXT) return@launch
            waiting.remove(key)
            this@WaitingAnswers.store.updateText(key, next)
        }
    }
}
