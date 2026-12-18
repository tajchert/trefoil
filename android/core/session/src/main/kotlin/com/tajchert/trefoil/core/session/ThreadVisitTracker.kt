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
     * Returns the undo for a command the server definitely did not apply; it does nothing once a visit or reset followed.
     */
    fun markUnread(threadId: String, watermark: String?): (() -> Unit)? {
        if (threadId != this.threadId) return null
        val pendingBefore = openPending
        val watermarkBefore = lastWatermark
        val markedBefore = markedUnread
        openPending = false
        lastWatermark = watermark
        markedUnread = true
        return {
            if (threadId == this.threadId && markedUnread && lastWatermark == watermark) {
                openPending = pendingBefore
                lastWatermark = watermarkBefore
                markedUnread = markedBefore
            }
        }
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
     * [unseenCompletion] is when the latest run finished, if the last recorded visit is older: as T3 `threadVisits`,
     * a completion no sent visit covers yet goes at once, so the open thread does not read as unread meanwhile.
     */
    fun evaluate(threadId: String?, eligible: Boolean, revision: Long, nowMillis: Long, watermark: String? = null, unseenCompletion: String? = null): Action {
        if (threadId == null || threadId != this.threadId || !eligible) return Action.None
        if (openPending) return send(true, revision, nowMillis, watermark)
        if (revision == lastRevision) return Action.None
        // A change that moved no watermark (another device's visit or mark-unread) has nothing new to record.
        if (watermark != null && watermark == lastWatermark) { lastRevision = revision; return Action.None }
        val elapsed = nowMillis - lastSentAt
        return if (elapsed >= throttleMillis || uncovered(unseenCompletion)) send(false, revision, nowMillis, watermark)
        else Action.Wait(throttleMillis - elapsed)
    }

    /** Whether [completedAt] is later than everything the last sent visit covered. */
    private fun uncovered(completedAt: String?): Boolean {
        val completed = completedAt?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: return false
        val sent = lastWatermark?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: return true
        return completed.isAfter(sent)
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
