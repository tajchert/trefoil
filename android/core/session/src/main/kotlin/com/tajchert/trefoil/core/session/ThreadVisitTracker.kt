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
    /** [markUnread] read its watermark from a repaint (memory or disk), not the thread's own stream: see [evaluate]. */
    private var rearmPending = false
    /** Counts [markUnread] calls, so an undo only reverts its own. */
    private var marks = 0L

    /** A new subscription for [threadId] (new selection or new connection): the next ready state is an open. */
    fun reset(threadId: String?) {
        this.threadId = threadId
        openPending = threadId != null
        lastRevision = -1L
        lastSentAt = 0L
        lastWatermark = null
        markedUnread = false
        rearmPending = false
    }

    /**
     * The user marked [threadId] unread. As T3 `threadVisits`, nothing already seen is visited again, so the open
     * thread stays unread until new activity moves its watermark or the user comes back to it ([returned]).
     * [live] says [watermark] came from the thread's own stream; otherwise the first live projection re-arms it.
     * Returns the undo for a command the server definitely did not apply; it does nothing once a visit or reset followed.
     */
    fun markUnread(threadId: String, watermark: String?, live: Boolean = true): (() -> Unit)? {
        if (threadId != this.threadId) return null
        val pendingBefore = openPending
        val watermarkBefore = lastWatermark
        val markedBefore = markedUnread
        val rearmBefore = rearmPending
        val mark = ++marks
        openPending = false
        lastWatermark = watermark
        markedUnread = true
        rearmPending = !live
        return {
            if (threadId == this.threadId && markedUnread && marks == mark) {
                openPending = pendingBefore
                lastWatermark = watermarkBefore
                markedUnread = markedBefore
                rearmPending = rearmBefore
            }
        }
    }

    /** The thread is on screen again: after [markUnread] this is a new open. */
    fun returned() {
        if (!markedUnread) return
        markedUnread = false
        rearmPending = false
        openPending = true
    }

    /**
     * [eligible] means connected, writable, fresh and the thread is on screen in the foreground;
     * [revision] changes whenever the thread's projection does, and [watermark] is its `updatedAt`.
     * [unseenCompletion] is when the latest run finished, if the last recorded visit is older: as T3 `threadVisits`,
     * a completion no sent visit covers yet goes at once, so the open thread does not read as unread meanwhile.
     * [live] says the projection came from the thread's own stream: the first live one after a [markUnread] on a repaint
     * becomes the mark's watermark, so the stale repaint's older `updatedAt` does not read as new activity and undo the mark.
     */
    fun evaluate(threadId: String?, eligible: Boolean, revision: Long, nowMillis: Long, watermark: String? = null, unseenCompletion: String? = null, live: Boolean = true): Action {
        if (threadId == null || threadId != this.threadId) return Action.None
        if (rearmPending && live) {
            rearmPending = false
            if (markedUnread) { lastWatermark = watermark; lastRevision = revision; return Action.None }
        }
        if (!eligible) return Action.None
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
        rearmPending = false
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
