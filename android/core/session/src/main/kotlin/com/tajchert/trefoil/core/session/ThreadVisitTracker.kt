package com.tajchert.trefoil.core.session

import java.time.Instant
import java.util.UUID
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Decides when to record a `thread.visit` for the thread the user is looking at, following T3's
 * client runtime: one open (`opened: true`) once the thread's projection is loaded, then
 * watermark-only visits (`opened` omitted) when new activity arrives, at most one per [throttleMillis].
 * It only decides; the caller sends fire-and-forget and never queues or replays.
 */
internal class ThreadVisitTracker(private val throttleMillis: Long = VISIT_THROTTLE_MS) {
    sealed interface Action {
        data object None : Action
        data class Send(val opened: Boolean) : Action
        /** Activity is waiting out the throttle; evaluate again after [millis]. */
        data class Wait(val millis: Long) : Action
    }

    private var threadId: String? = null
    private var openPending = false
    private var lastRevision = -1L
    private var lastSentAt = 0L
    private var lastWatermark: String? = null
    private var markedUnread = false

    /** A new subscription for [threadId] (new selection or new connection): the next ready state is an open. */
    fun reset(threadId: String?) {
        this.threadId = threadId
        openPending = threadId != null
        lastRevision = -1L
        lastSentAt = 0L
        lastWatermark = null
        markedUnread = false
    }

    /**
     * The user marked [threadId] unread. As T3 `threadVisits`, nothing already seen is visited again, so the open
     * thread stays unread until new activity moves its watermark or the user comes back to it ([returned]).
     */
    fun markUnread(threadId: String, watermark: String?) {
        if (threadId != this.threadId) return
        openPending = false
        lastWatermark = watermark
        markedUnread = true
    }

    /** The thread is on screen again: after [markUnread] this is a new open. */
    fun returned() {
        if (!markedUnread) return
        markedUnread = false
        openPending = true
    }

    /**
     * [eligible] means connected, writable, fresh and the thread is on screen in the foreground;
     * [revision] changes whenever the thread's projection does, and [watermark] is its `updatedAt`.
     */
    fun evaluate(threadId: String?, eligible: Boolean, revision: Long, nowMillis: Long, watermark: String? = null): Action {
        if (threadId == null || threadId != this.threadId || !eligible) return Action.None
        if (openPending) return send(true, revision, nowMillis, watermark)
        if (revision == lastRevision) return Action.None
        // A change that moved no watermark (another device's visit or mark-unread) has nothing new to record.
        if (watermark != null && watermark == lastWatermark) { lastRevision = revision; return Action.None }
        val elapsed = nowMillis - lastSentAt
        return if (elapsed >= throttleMillis) send(false, revision, nowMillis, watermark) else Action.Wait(throttleMillis - elapsed)
    }

    private fun send(opened: Boolean, revision: Long, nowMillis: Long, watermark: String?): Action {
        openPending = false
        markedUnread = false
        lastRevision = revision
        lastSentAt = nowMillis
        lastWatermark = watermark
        return Action.Send(opened)
    }

    companion object {
        const val VISIT_THROTTLE_MS = 10_000L

        /** The thread's `updatedAt` in [projection]; null when it is missing or unparseable. */
        fun watermark(projection: JsonObject): String? =
            ((projection["thread"] as? JsonObject)?.get("updatedAt") as? kotlinx.serialization.json.JsonPrimitive)
                ?.takeIf { it.isString }?.content?.takeIf { runCatching { Instant.parse(it) }.isSuccess }

        /** `visitedAt` is the thread's own `updatedAt` (as T3 clients do), so device clock skew cannot mark unseen work read; without one no visit is sent. */
        fun command(threadId: String, projection: JsonObject, opened: Boolean): JsonObject? {
            val updatedAt = watermark(projection) ?: return null
            return buildJsonObject {
                put("type", "thread.visit"); put("commandId", UUID.randomUUID().toString()); put("threadId", threadId)
                put("visitedAt", updatedAt)
                if (opened) put("opened", true)
            }
        }
    }
}
