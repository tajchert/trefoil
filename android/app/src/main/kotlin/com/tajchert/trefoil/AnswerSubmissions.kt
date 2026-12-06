package com.tajchert.trefoil

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Answers to `user_input` requests that must not be sent again: in flight, or sent and still listed on their thread.
 * [tryStart] checks and claims synchronously, so two taps before a recomposition send once. A failure frees the request at once
 * (the UI keeps its drafts for a retry); a success holds it until [reconcile] sees the request gone from its thread.
 * Lives in the view model, so a rotation or reopening the thread does not drop the hold.
 */
internal class AnswerSubmissions {
    private data class Entry(val threadId: String?, val inFlight: Boolean)
    private var entries = emptyMap<String, Entry>()
    private var lastThreadId: String? = null
    private var lastRequestIds: Set<String>? = null
    private val _pending = MutableStateFlow<Set<String>>(emptySet())
    /** Request ids whose answer is in flight or awaiting the request to leave its thread. */
    val pending: StateFlow<Set<String>> = _pending.asStateFlow()

    @Synchronized fun tryStart(requestId: String, threadId: String?): Boolean {
        if (requestId in entries) return false
        publish(entries + (requestId to Entry(threadId, inFlight = true)))
        return true
    }

    @Synchronized fun settled(requestId: String, success: Boolean) {
        val entry = entries[requestId] ?: return
        val gone = entry.threadId == lastThreadId && lastRequestIds?.contains(requestId) == false
        publish(if (!success || gone) entries - requestId else entries + (requestId to entry.copy(inFlight = false)))
    }

    /** The selected thread [threadId] now lists [requestIds]: sent answers for that thread whose request is gone are released. */
    @Synchronized fun reconcile(threadId: String?, requestIds: Set<String>) {
        lastThreadId = threadId; lastRequestIds = requestIds
        val next = entries.filter { (id, entry) -> entry.inFlight || entry.threadId != threadId || id in requestIds }
        if (next.size != entries.size) publish(next)
    }

    private fun publish(next: Map<String, Entry>) { entries = next; _pending.value = next.keys }
}
