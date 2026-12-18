// The coalescing and the text-only row patch follow T3 Code (MIT) d090ef318ba (coalesce burst deltas, O(1) row replace)
// and 739a47619e6 / 4683bcdf1f9 / d9feff2b482 (a streamed delta re-projects only its row).
package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.ConversationMessage
import com.tajchert.trefoil.core.model.ToolActivity
import com.tajchert.trefoil.core.protocol.objects
import com.tajchert.trefoil.core.protocol.string
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlin.coroutines.CoroutineContext

/**
 * The rows streamed text grew since the shown presentation was derived: message records ([messageIds]) and turn items
 * ([itemIds]). [textOnly] stays true while every change since then was a text delta that keeps its row streaming (not
 * `done`); anything else (an event, a done delta, a replaced projection) clears it, and the next presentation is derived in
 * full. Not thread-safe: the client guards it with its lifecycle lock.
 */
internal class TextDeltaTargets {
    val messageIds = LinkedHashSet<String>()
    val itemIds = LinkedHashSet<String>()
    var textOnly = true; private set

    /** Records one applied stream [item] (`event` or `text-delta`). */
    fun note(item: JsonObject) {
        if (!textOnly) return
        if (item.string("kind") != "text-delta" || item.flagTrue("done")) { textOnly = false; return }
        val id = item.string("id").ifEmpty { textOnly = false; return }
        when (item.string("target")) {
            "message" -> messageIds += id
            "turn-item" -> itemIds += id
            // A plan record is not shown itself; its `proposed_plan` mirror item is.
            "plan" -> Unit
            else -> { textOnly = false; return }
        }
        item.string("mirrorItemId").takeIf { it.isNotEmpty() }?.let { itemIds += it }
    }

    /** Something other than a streaming text delta changed the projection. */
    fun invalidate() { textOnly = false }

    /** The targets gathered so far when they allow the fast path (null otherwise); starts afresh from the current projection. */
    fun take(): Targets? {
        val taken = if (textOnly) Targets(messageIds.toSet(), itemIds.toSet()) else null
        messageIds.clear(); itemIds.clear(); textOnly = true
        return taken
    }

    class Targets(val messageIds: Set<String>, val itemIds: Set<String>)
}

private val MESSAGE_ITEM_TYPES = setOf("user_message", "assistant_message")
private val STREAMED_ACTIVITY_TYPES = setOf("reasoning", "proposed_plan")

/**
 * [previous] (derived from a projection that [projection] extends by streaming text deltas only) with just the rows those
 * deltas touched derived again from [projection]: the [ConversationMessage]s of [Targets.messageIds] and the
 * [ToolActivity]s of the streamed items in [Targets.itemIds]. Every other row and field keeps its instance. Equal to
 * `threadPresentation(projection)` (see `PresentationCoalescingTest`); null when the patch cannot be exact, and the caller
 * then derives in full: a projection without `visibleTurnItems`, a streamed user message, or rows that do not line up.
 */
internal fun patchTextPresentation(previous: ThreadPresentation, projection: JsonObject, targets: TextDeltaTargets.Targets): ThreadPresentation? {
    if (targets.messageIds.isEmpty() && targets.itemIds.isEmpty()) return previous
    val rows = (projection["visibleTurnItems"] as? JsonArray) ?: return null
    val messageIds = HashSet(targets.messageIds)
    val activityIds = HashSet<String>()
    // Which shown rows the streamed items are: a mirrored message, or a reasoning or plan activity.
    for (element in rows) {
        val row = element as? JsonObject ?: continue
        val item = row["item"] as? JsonObject ?: continue
        val id = item.string("id").ifEmpty { row.string("sourceItemId") }
        if (id !in targets.itemIds) continue
        when (item.string("type")) {
            in MESSAGE_ITEM_TYPES -> messageIds += item.string("messageId").ifEmpty { return null }
            in STREAMED_ACTIVITY_TYPES -> activityIds += id
            else -> return null
        }
    }
    // User text feeds the queue, Steer and compaction rules; only assistant text takes the fast path.
    if (messageIds.isNotEmpty()) {
        val roles = HashMap<String, String>()
        projection.objects("messages").forEach { if (it.string("id") in messageIds) roles[it.string("id")] = it.string("role") }
        if (roles.values.any { it != "assistant" }) return null
    }
    val messageItems = ArrayList<JsonObject>(); val activityItems = ArrayList<JsonObject>()
    for (element in rows) {
        val row = element as? JsonObject ?: continue
        val item = row["item"] as? JsonObject ?: continue
        val id = item.string("id").ifEmpty { row.string("sourceItemId") }
        val messageId = item.string("messageId")
        if (messageId.isNotEmpty() && messageId in messageIds) {
            if (item.string("type") == "user_message") return null
            messageItems += row
        }
        if (id in activityIds) activityItems += row
    }
    // The same stable order as [presentationItems], restricted to these rows.
    fun shown(selected: List<JsonObject>) = selected.sortedBy(::rowPosition).mapNotNull(::presentationItem)
    val messages = replaceRows(previous.messages, conversationMessages(projection, shown(messageItems)), messageIds) { it.id } ?: return null
    val activities = replaceRows(previous.activities, toolActivities(projection, shown(activityItems)), activityIds) { it.id } ?: return null
    return if (messages === previous.messages && activities === previous.activities) previous else previous.copy(messages = messages, activities = activities)
}

/**
 * [previous] with its rows of [ids] replaced, in order, by [fresh] (the same rows derived again); unchanged rows keep their
 * instance. Null when [fresh] does not hold exactly as many rows per id as [previous].
 */
private fun <T : Any> replaceRows(previous: List<T>, fresh: List<T>, ids: Set<String>, id: (T) -> String): List<T>? {
    if (ids.isEmpty()) return previous
    val byId = fresh.groupBy(id)
    val cursor = HashMap<String, Int>()
    var changed: MutableList<T>? = null
    previous.forEachIndexed { index, row ->
        val key = id(row)
        if (key !in ids) return@forEachIndexed
        val position = cursor[key] ?: 0
        val replacement = byId[key]?.getOrNull(position) ?: return null
        cursor[key] = position + 1
        if (replacement != row) (changed ?: previous.toMutableList().also { changed = it })[index] = replacement
    }
    if (byId.any { (key, list) -> (cursor[key] ?: 0) != list.size }) return null
    return changed ?: previous
}

/**
 * Publishes derived state at most once per [windowMillis] and derives it off the caller's lock on [context]
 * (T3 d090ef318ba, one frame of a burst at a time). [request] marks the source changed; the first request of a quiet
 * period starts a job that waits [windowMillis] (so a burst of deltas coalesces), [capture]s the latest source under
 * [lock], [derive]s it without the lock and [publish]es the result under the lock again, then repeats while requests
 * arrived meanwhile. Publishing always follows source order: a job publishes only while it is still the current one, and
 * [cancel] (a newer state published directly) drops whatever is under way. While [pause]d nothing is derived; a request
 * is remembered and derived at once when resumed. Every method except the job itself is called with [lock] held.
 */
internal class FramePresenter<S : Any, D>(
    private val scope: CoroutineScope,
    private val lock: Any,
    private val windowMillis: Long,
    private val context: CoroutineContext,
    private val capture: () -> S?,
    private val derive: (S) -> D,
    private val publish: (S, D) -> Unit,
    /** A derivation threw: nothing was published, and the source needs repairing (the client refetches). Under [lock]. */
    private val failed: (S, Exception) -> Unit = { _, _ -> },
) {
    private var job: Job? = null
    private var dirty = false
    private var paused = false

    /** A derivation is due (requested and not yet published, or under way). */
    val pending: Boolean get() = dirty || job != null

    fun request() {
        dirty = true
        if (!paused && job == null) start(windowMillis)
    }

    fun cancel() {
        dirty = false
        job?.cancel(); job = null
    }

    fun pause(value: Boolean) {
        if (paused == value) return
        paused = value
        if (value) {
            // A frame under way already took its source: it is due again once resumed.
            job?.let { it.cancel(); job = null; dirty = true }
        } else if (dirty && job == null) start(0)
    }

    /**
     * Derives and publishes what is due now, on the caller's thread (with [lock] held), even while paused: before the
     * source is dropped (a disconnect) or a command validates against the published state.
     */
    fun flush() {
        if (!pending) return
        job?.cancel(); job = null; dirty = false
        val source = capture() ?: return
        // A disconnect flushes too: a failure is reported, never thrown into it.
        try { publish(source, derive(source)) } catch (error: CancellationException) { throw error } catch (error: Exception) { failed(source, error) }
    }

    private fun start(wait: Long) {
        val next = scope.launch(context, start = CoroutineStart.LAZY) { frames(wait) }
        job = next
        next.start()
    }

    private suspend fun frames(firstWait: Long) {
        val self = kotlin.coroutines.coroutineContext[Job]
        var wait = firstWait
        try {
            while (true) {
                if (wait > 0) delay(wait)
                val source = synchronized(lock) {
                    if (job !== self) return
                    dirty = false
                    capture() ?: return
                }
                val derived = try { derive(source) } catch (error: CancellationException) { throw error } catch (error: Exception) {
                    // A derivation that throws publishes nothing; the client repairs the source, and its next request retries.
                    synchronized(lock) { if (job === self) failed(source, error) }
                    return
                }
                synchronized(lock) {
                    if (job !== self) return
                    // A throwing publish must not escape into the client's scope (it would cancel it); it is a failed frame.
                    try { publish(source, derived) } catch (error: CancellationException) { throw error } catch (error: Exception) { failed(source, error); return }
                    if (!dirty || paused) return
                }
                wait = windowMillis
            }
        } finally {
            // However the loop ends (done, stale, a throwing publish, cancellation), a current job no longer runs.
            synchronized(lock) { if (job === self) job = null }
        }
    }
}
