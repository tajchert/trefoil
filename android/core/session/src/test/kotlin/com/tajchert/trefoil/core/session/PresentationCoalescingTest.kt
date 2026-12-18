package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.protocol.objects
import com.tajchert.trefoil.core.protocol.string
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/** The per-frame coalescing of live stream items and the text-only row patch ([patchTextPresentation], [FramePresenter]). */
class PresentationCoalescingTest {
    private fun obj(text: String) = Json.parseToJsonElement(text).jsonObject

    /** [turns] settled turns (user, reasoning, assistant) and a streaming last turn with a streamed plan. */
    private fun projection(turns: Int): JsonObject {
        val items = ArrayList<String>(); val messages = ArrayList<String>()
        fun item(id: String, type: String, ordinal: Int, text: String, streaming: Boolean, extra: String = "") =
            """{"id":"$id","type":"$type","threadId":"t","runId":null,"nodeId":null,"text":"$text","ordinal":$ordinal,"status":"${if (streaming) "running" else "completed"}","streaming":$streaming$extra}"""
        for (turn in 0..turns) {
            val live = turn == turns
            items += item("u-$turn", "user_message", turn * 4, "Question $turn", false, ""","messageId":"m-u-$turn"""")
            messages += """{"id":"m-u-$turn","role":"user","text":"Question $turn","streaming":false}"""
            items += item("r-$turn", "reasoning", turn * 4 + 1, "Thinking $turn", live)
            items += item("a-$turn", "assistant_message", turn * 4 + 2, "Answer $turn", live, ""","messageId":"m-a-$turn"""")
            messages += """{"id":"m-a-$turn","role":"assistant","text":"Answer $turn","streaming":$live}"""
        }
        items += """{"id":"pi","type":"proposed_plan","threadId":"t","runId":null,"nodeId":null,"planId":"p1","markdown":"# Plan","ordinal":${turns * 4 + 3},"status":"running","streaming":true}"""
        val rows = items.mapIndexed { position, item -> """{"position":$position,"visibility":"local","sourceThreadId":"t","sourceItemId":"${obj(item).string("id")}","item":$item}""" }
        return obj("""{"thread":{"id":"t","title":"T"},"updatedAt":"2026-01-01T00:00:00Z","runs":[],"attempts":[],"runtimeRequests":[],
            "messages":[${messages.joinToString(",")}],"plans":[{"id":"p1","kind":"proposed_plan","status":"draft","markdown":"# Plan"}],
            "turnItems":[${items.joinToString(",")}],"visibleTurnItems":[${rows.joinToString(",")}]}""")
    }

    private fun turnItem(p: JsonObject, id: String) = p.objects("turnItems").single { it.string("id") == id }
    private fun messageText(p: JsonObject, id: String) = p.objects("messages").single { it.string("id") == id }.string("text")

    /** One random stream item applicable to [p], or null when the chosen row no longer streams. */
    private fun randomItem(random: Random, p: JsonObject, turns: Int, at: Int): JsonObject? {
        val chunk = listOf("a", " b", "c\n", "dé", "!").random(random)
        val done = random.nextInt(25) == 0
        val time = "2026-01-02T00:00:%02dZ".format(at % 60)
        return when (random.nextInt(10)) {
            in 0..3 -> obj("""{"kind":"text-delta","target":"message","id":"m-a-$turns","mirrorItemId":"a-$turns","offset":${messageText(p, "m-a-$turns").length},"chunk":"$chunk","done":$done,"occurredAt":"$time"}""")
            in 4..6 -> turnItem(p, "r-$turns").let { obj("""{"kind":"text-delta","target":"turn-item","id":"r-$turns","offset":${it.string("text").length},"chunk":"$chunk","done":$done,"occurredAt":"$time"}""") }
            7 -> obj("""{"kind":"text-delta","target":"plan","id":"p1","mirrorItemId":"pi","offset":${p.objects("plans").single().string("markdown").length},"chunk":"$chunk","occurredAt":"$time"}""")
            8 -> obj("""{"kind":"event","event":{"type":"thread.metadata-updated","threadId":"t","occurredAt":"$time","payload":{"id":"t","title":"T $at"}}}""")
            else -> obj("""{"kind":"event","event":{"type":"message.updated","threadId":"t","occurredAt":"$time","payload":{"id":"m-u-0","role":"user","text":"Edited $at","streaming":false}}}""")
        }
    }

    private fun apply(p: JsonObject, item: JsonObject): JsonObject? =
        if (item.string("kind") == "text-delta") ThreadEventApply.applyTextDelta(p, item) else ThreadEventApply.applyEvent(p, item["event"]!!.jsonObject)

    @Test fun aCoalescedBurstEqualsApplyingItsItemsOneByOne() {
        var patchedFrames = 0
        for (seed in 0 until 40) {
            val random = Random(seed)
            val turns = 3
            var p = projection(turns)
            var shown = threadPresentation(p)
            val targets = TextDeltaTargets()
            for (step in 0 until 120) {
                val item = randomItem(random, p, turns, step) ?: continue
                p = apply(p, item) ?: continue
                targets.note(item)
                if (random.nextInt(4) != 0 && step != 119) continue
                // A frame: the patch from the last shown rows must equal deriving the whole projection again.
                val taken = targets.take()
                val patched = taken?.let { patchTextPresentation(shown, p, it) }
                val full = threadPresentation(p)
                assertEquals("seed $seed step $step", full, patched ?: full)
                if (patched != null && taken != null) {
                    patchedFrames++
                    val touchedMessages = taken.messageIds + taken.itemIds.filter { it.startsWith("a-") }.map { "m-$it" }
                    shown.messages.forEachIndexed { index, row -> if (row.id !in touchedMessages) assertSame("seed $seed message ${row.id}", row, patched.messages[index]) }
                    shown.activities.forEachIndexed { index, row -> if (row.id !in taken.itemIds) assertSame("seed $seed activity ${row.id}", row, patched.activities[index]) }
                    assertSame(shown.runs, patched.runs); assertSame(shown.queuedMessages, patched.queuedMessages)
                }
                shown = patched ?: full
            }
        }
        assertTrue("the fast path ran ($patchedFrames frames)", patchedFrames > 100)
    }

    @Test fun eventsAndDoneDeltasTakeTheFullPath() {
        val targets = TextDeltaTargets()
        targets.note(obj("""{"kind":"text-delta","target":"turn-item","id":"r-1","offset":0,"chunk":"x"}"""))
        assertNotNull(targets.take())
        targets.note(obj("""{"kind":"text-delta","target":"turn-item","id":"r-1","offset":0,"chunk":"x","done":true}"""))
        assertNull(targets.take())
        targets.note(obj("""{"kind":"event","event":{"type":"thread.updated"}}"""))
        assertNull(targets.take())
        targets.note(obj("""{"kind":"text-delta","target":"future","id":"r-1","offset":0,"chunk":"x"}"""))
        assertNull(targets.take())
        // Taking starts afresh.
        assertNotNull(targets.take())
    }

    @Test fun streamedUserTextIsNotPatched() {
        val p = projection(1)
        val shown = threadPresentation(p)
        val user = obj("""{"kind":"text-delta","target":"message","id":"m-u-1","mirrorItemId":"u-1","offset":10,"chunk":"?","occurredAt":"2026-01-02T00:00:00Z"}""")
        val targets = TextDeltaTargets().apply { note(user) }.take()!!
        assertNull(patchTextPresentation(shown, p, targets))
    }

    @Test fun aProjectionWithoutVisibleRowsIsNotPatched() {
        val p = JsonObject(projection(1).filterKeys { it != "visibleTurnItems" })
        val targets = TextDeltaTargets().apply { note(obj("""{"kind":"text-delta","target":"turn-item","id":"r-1","offset":0,"chunk":"x"}""")) }.take()!!
        assertNull(patchTextPresentation(threadPresentation(p), p, targets))
    }

    private class Harness(window: Long) : AutoCloseable {
        val lock = Any()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var source = 0
        val derived = AtomicInteger()
        val published = ArrayList<Int>()
        val presenter = FramePresenter<Int, Int>(scope, lock, window, Dispatchers.Default,
            capture = { source }, derive = { derived.incrementAndGet(); it * 10 }, publish = { s, d -> assertEquals(s * 10, d); published += s })
        fun push(value: Int) = synchronized(lock) { source = value; presenter.request() }
        suspend fun settle() = withTimeout(30_000) { while (synchronized(lock) { presenter.pending }) delay(5) }
        override fun close() = scope.cancel()
    }

    @Test fun aBurstIsDerivedOncePerFrameAndEndsOnTheLatestSource() = runBlocking {
        Harness(window = 40).use { h ->
            for (value in 1..200) h.push(value)
            h.settle()
            assertEquals(200, synchronized(h.lock) { h.published.last() })
            assertTrue("derived ${h.derived.get()} times", h.derived.get() <= 3)
            // Publishes follow source order.
            assertEquals(h.published.sorted(), h.published)
        }
    }

    @Test fun cancelDropsTheFrameUnderWay() = runBlocking {
        Harness(window = 60).use { h ->
            h.push(1)
            synchronized(h.lock) { h.presenter.cancel() }
            delay(150)
            assertTrue(synchronized(h.lock) { h.published.isEmpty() })
            h.push(2); h.settle()
            assertEquals(listOf(2), synchronized(h.lock) { h.published.toList() })
        }
    }

    @Test fun pausedRequestsAreDerivedOnceOnResume() = runBlocking {
        Harness(window = 20).use { h ->
            synchronized(h.lock) { h.presenter.pause(true) }
            for (value in 1..50) h.push(value)
            delay(100)
            assertEquals(0, h.derived.get())
            synchronized(h.lock) { h.presenter.pause(false) }
            h.settle()
            assertEquals(1, h.derived.get())
            assertEquals(listOf(50), synchronized(h.lock) { h.published.toList() })
        }
    }

    @Test fun aFailedDerivationPublishesNothingReportsItAndTheNextRequestRetries() = runBlocking {
        val lock = Any()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            var source = 0
            val published = ArrayList<Int>()
            val failures = ArrayList<Int>()
            val presenter = FramePresenter<Int, Int>(scope, lock, 10, Dispatchers.Default,
                capture = { source }, derive = { if (it == 1) error("boom") else it }, publish = { s, _ -> published += s },
                failed = { s, _ -> failures += s })
            synchronized(lock) { source = 1; presenter.request() }
            withTimeout(30_000) { while (synchronized(lock) { presenter.pending }) delay(5) }
            assertTrue(synchronized(lock) { published.isEmpty() })
            assertEquals(listOf(1), synchronized(lock) { failures.toList() })
            synchronized(lock) { source = 2; presenter.request() }
            withTimeout(30_000) { while (synchronized(lock) { presenter.pending }) delay(5) }
            assertEquals(listOf(2), synchronized(lock) { published.toList() })
        } finally { scope.cancel() }
    }

    @Test fun aThrowingPublishDoesNotStallThePresenter() = runBlocking {
        val lock = Any()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            var source = 0
            val published = ArrayList<Int>()
            val failures = ArrayList<Int>()
            val presenter = FramePresenter<Int, Int>(scope, lock, 10, Dispatchers.Default,
                capture = { source }, derive = { it }, publish = { s, _ -> if (s == 1) error("boom"); published += s },
                failed = { s, _ -> failures += s })
            synchronized(lock) { source = 1; presenter.request() }
            withTimeout(30_000) { while (synchronized(lock) { presenter.pending }) delay(5) }
            assertEquals(listOf(1), synchronized(lock) { failures.toList() })
            assertTrue("the scope survives", scope.coroutineContext[kotlinx.coroutines.Job]!!.isActive)
            synchronized(lock) { source = 2; presenter.request() }
            withTimeout(30_000) { while (synchronized(lock) { presenter.pending }) delay(5) }
            assertEquals(listOf(2), synchronized(lock) { published.toList() })
        } finally { scope.cancel() }
    }

    @Test fun pausingDuringADerivationKeepsItsSourceDue() = runBlocking {
        val lock = Any()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            var source = 0
            val published = ArrayList<Int>()
            val entered = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            val presenter = FramePresenter<Int, Int>(scope, lock, 5, Dispatchers.Default,
                capture = { source }, derive = { if (it == 1) { entered.countDown(); release.await() }; it }, publish = { s, _ -> published += s })
            synchronized(lock) { source = 1; presenter.request() }
            assertTrue(entered.await(30, java.util.concurrent.TimeUnit.SECONDS))
            // Backgrounded while the frame derives: the frame is dropped, but what it took is still owed.
            synchronized(lock) { presenter.pause(true) }
            release.countDown()
            delay(100)
            assertTrue(synchronized(lock) { published.isEmpty() && presenter.pending })
            synchronized(lock) { source = 2; presenter.pause(false) }
            withTimeout(30_000) { while (synchronized(lock) { presenter.pending }) delay(5) }
            assertEquals(listOf(2), synchronized(lock) { published.toList() })
        } finally { scope.cancel() }
    }

    @Test fun flushPublishesWhatIsDueAtOnceEvenWhilePaused() = runBlocking {
        Harness(window = 10_000).use { h ->
            h.push(1); h.push(2)
            synchronized(h.lock) { h.presenter.pause(true); h.push(3); h.presenter.flush() }
            assertEquals(listOf(3), synchronized(h.lock) { h.published.toList() })
            assertTrue(!synchronized(h.lock) { h.presenter.pending })
            // Nothing due: a flush does nothing.
            synchronized(h.lock) { h.presenter.flush() }
            assertEquals(1, h.derived.get())
        }
    }
}
