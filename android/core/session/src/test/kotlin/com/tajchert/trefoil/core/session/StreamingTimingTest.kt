package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.ThreadSummary
import com.tajchert.trefoil.core.protocol.objects
import com.tajchert.trefoil.core.protocol.string
import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * JVM timing of the live path (docs/reference/perf-measurement.md): a burst of streamed text deltas on a large thread, shown
 * per delta in full (before) or coalesced per frame with the text-only row patch (after), and one shell thread update on a
 * long thread list. One smoke pass without `-Ptrefoil.perf`, as in [ThreadPresentationTimingTest].
 */
class StreamingTimingTest {
    private val turns = 400
    private val burst = 50

    @Test fun burstOfTextDeltas() {
        val start = streamingProjection(turns)
        val shown = threadPresentation(start)
        val deltas = deltas(start, burst)
        // Before: every delta derived the whole presentation under the client's lock.
        val before = PerfTiming.measure("delta burst x$burst, full derive each (400 turns)", warmup = 3, iterations = 10) {
            var p = start; var last = shown
            for (delta in deltas) { p = ThreadEventApply.applyTextDelta(p, delta)!!; last = threadPresentation(p) }
            last
        }
        // After: every delta is applied, and a frame re-derives only the streamed row (one frame for the burst here).
        val after = PerfTiming.measure("delta burst x$burst, one patched frame (400 turns)", warmup = 3, iterations = 10) {
            var p = start; val targets = TextDeltaTargets()
            for (delta in deltas) { p = ThreadEventApply.applyTextDelta(p, delta)!!; targets.note(delta) }
            patchTextPresentation(shown, p, targets.take()!!)!!
        }
        assertEquals(before, after)
        PerfTiming.measure("single delta, full derive (400 turns)", iterations = 30) { threadPresentation(ThreadEventApply.applyTextDelta(start, deltas[0])!!) }
        PerfTiming.measure("single delta, text patch (400 turns)", iterations = 30) {
            patchTextPresentation(shown, ThreadEventApply.applyTextDelta(start, deltas[0])!!, TextDeltaTargets().apply { note(deltas[0]) }.take()!!)
        }
    }

    @Test fun shellThreadUpdate() {
        val threads = (0 until 2_000).map { ThreadSummary("thread-$it", "project-${it % 20}", "Thread $it", createdAt = "2026-11-%02dT00:00:00Z".format(1 + it % 28), settledAt = if (it % 3 == 0) "2026-12-01T00:00:00Z" else null) }
        val cut = java.time.Instant.parse("2026-12-10T00:00:00Z").toEpochMilli()
        val updated = threads[1_234].copy(title = "Renamed", updatedAt = "2026-12-18T00:00:00Z")
        val before = PerfTiming.measure("shell thread.updated, filter+append+2 count keys (2000)", iterations = 200) {
            val next = threads.filterNot { it.id == updated.id } + updated
            olderSettledCountKey(next, cut) != olderSettledCountKey(threads, cut)
            next
        }
        val after = PerfTiming.measure("shell thread.updated, in place (2000)", iterations = 200) {
            val edits = ShellRowEdits(threads) { it.id }
            val old = edits.upsert(updated)
            assertNotNull(old)
            olderSettledCountEntry(old!!, cut) != olderSettledCountEntry(updated, cut)
            edits.result
        }
        assertEquals(before.toSet(), after.toSet())
    }

    private fun deltas(start: JsonObject, count: Int): List<JsonObject> {
        var offset = start.objects("messages").last().string("text").length
        return (0 until count).map { index ->
            val chunk = "word$index "
            buildJsonObject {
                put("kind", "text-delta"); put("target", "message"); put("id", "assistant-${turns - 1}"); put("mirrorItemId", "item-assistant-${turns - 1}")
                put("offset", offset); put("chunk", chunk); put("occurredAt", "2026-12-18T00:00:%02dZ".format(index % 60))
            }.also { offset += chunk.length }
        }
    }

    /** [turns] turns of a user prompt, four tool items and an answer; the last answer streams. Shown through `visibleTurnItems`. */
    private fun streamingProjection(turns: Int): JsonObject {
        val items = ArrayList<JsonObject>()
        var ordinal = 0
        val messages = buildJsonArray {
            repeat(turns) { t ->
                val live = t == turns - 1
                add(buildJsonObject { put("id", "user-$t"); put("role", "user"); put("text", "Prompt $t"); put("runId", "run-$t") })
                add(buildJsonObject { put("id", "assistant-$t"); put("role", "assistant"); put("text", "Answer $t. " + "Detail. ".repeat(20)); put("runId", "run-$t"); put("streaming", live) })
                items += buildJsonObject { put("id", "item-user-$t"); put("type", "user_message"); put("messageId", "user-$t"); put("text", "Prompt $t"); put("runId", "run-$t"); put("ordinal", ordinal++) }
                repeat(4) { s ->
                    items += buildJsonObject {
                        put("id", "item-$t-$s"); put("type", "command_execution"); put("status", "completed"); put("runId", "run-$t"); put("toolName", "tool-$s")
                        put("ordinal", ordinal++); put("input", "./gradlew test"); put("output", (1..14).joinToString("\n") { "case $it PASSED" }); put("exitCode", 0)
                    }
                }
                items += buildJsonObject {
                    put("id", "item-assistant-$t"); put("type", "assistant_message"); put("messageId", "assistant-$t"); put("text", "Answer $t. " + "Detail. ".repeat(20))
                    put("runId", "run-$t"); put("ordinal", ordinal++); put("status", if (live) "running" else "completed"); put("streaming", live)
                }
            }
        }
        return buildJsonObject {
            put("thread", buildJsonObject { put("id", "perf-thread"); put("runtimeMode", "full-access") })
            put("updatedAt", "2026-12-18T00:00:00Z")
            put("messages", messages)
            put("turnItems", JsonArray(items))
            put("visibleTurnItems", JsonArray(items.mapIndexed { position, item ->
                buildJsonObject { put("position", position); put("visibility", "local"); put("sourceThreadId", "perf-thread"); put("sourceItemId", item.string("id")); put("item", item) }
            }))
            put("runs", buildJsonArray {
                repeat(turns) { t -> add(buildJsonObject { put("id", "run-$t"); put("status", if (t == turns - 1) "running" else "completed"); put("ordinal", t); put("userMessageId", "user-$t") }) }
            })
        }
    }
}
