package com.tajchert.trefoil.core.session

import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** An in-memory [ThreadDiskStore] with the production sequencing, counting writes. */
internal class MemoryThreadDiskStore : ThreadDiskStore {
    private val sequencer = ThreadDiskSequencer()
    val entries = linkedMapOf<Pair<String, String>, CachedThreadWindow>()
    val writes = AtomicLong()
    override fun ticket(environmentId: String) = sequencer.ticket(environmentId)
    /** Per-thread read latency, for selections that race a slow disk. */
    @Volatile var readDelays: Map<String, Long> = emptyMap()
    override fun valid(environmentId: String, ticket: ThreadDiskTicket) = sequencer.valid(environmentId, ticket)
    override fun valid(environmentId: String, threadId: String, ticket: ThreadDiskTicket) = sequencer.valid(environmentId, threadId, ticket)
    override suspend fun contains(environmentId: String, threadId: String) = synchronized(this) { (environmentId to threadId) in entries }
    override suspend fun read(environmentId: String, threadId: String): CachedThreadWindow? {
        readDelays[threadId]?.let { kotlinx.coroutines.delay(it) }
        return synchronized(this) { entries[environmentId to threadId] }
    }
    override suspend fun delete(environmentId: String, threadId: String) = synchronized(this) {
        sequencer.invalidate(environmentId, threadId); entries.remove(environmentId to threadId); Unit
    }
    /** Per kept-set latency of [retainThreads], and the kept sets in the order they ran. */
    @Volatile var retainDelays: Map<Set<String>, Long> = emptyMap()
    val retained: MutableList<Set<String>> = java.util.Collections.synchronizedList(mutableListOf())
    override suspend fun retainThreads(environmentId: String, threadIds: Set<String>) {
        retainDelays[threadIds]?.let { kotlinx.coroutines.delay(it) }
        synchronized(this) {
            retained += threadIds
            sequencer.invalidateThreadsExcept(environmentId, threadIds); entries.keys.removeAll { it.first == environmentId && it.second !in threadIds }
        }
    }
    /** An eviction or another process removed the entry behind the cache's back. */
    fun evict(environmentId: String, threadId: String) = synchronized(this) { entries.remove(environmentId to threadId); Unit }
    override suspend fun write(window: CachedThreadWindow, ticket: ThreadDiskTicket): Boolean = synchronized(this) {
        if (!sequencer.mayCommit(window.environmentId, window.threadId, ticket)) return false
        writes.incrementAndGet()
        entries[window.environmentId to window.threadId] = window
        sequencer.committed(window.environmentId, window.threadId, ticket)
        true
    }
    override suspend fun deleteEnvironment(environmentId: String) = synchronized(this) {
        sequencer.invalidate(environmentId); entries.keys.removeAll { it.first == environmentId }; Unit
    }
    override suspend fun retainOnly(environmentIds: Set<String>) = synchronized(this) {
        sequencer.invalidateAllExcept(environmentIds); entries.keys.removeAll { it.first !in environmentIds }; Unit
    }
}

class ThreadDiskCacheTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @After fun tearDown() { scope.cancel() }

    private fun projection(text: String) = buildJsonObject {
        put("messages", buildJsonArray { add(buildJsonObject { put("id", "m"); put("role", "assistant"); put("text", text) }) })
        put("turnItems", buildJsonArray { }); put("runs", buildJsonArray { }); put("runtimeRequests", buildJsonArray { })
    }
    private fun window(text: String, env: String = "env", thread: String = "t") = CachedThreadWindow(env, thread, projection(text), 1_000)
    private fun gzip(text: String) = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(text.encodeToByteArray()) } }.toByteArray()
    private fun test(block: suspend () -> Unit) = runBlocking { withTimeout(20_000) { block() } }

    @Test fun codecRoundTripsTheProjectionAndIsCompressed() {
        val big = window("x".repeat(200_000))
        val bytes = ThreadDiskCodec.encode(big)!!
        assertTrue("gzip shrinks repetitive transcripts", bytes.size < 10_000)
        val read = ThreadDiskCodec.decode(bytes, "env", "t")!!
        assertEquals(big.projection, read.projection)
        assertEquals(1_000L, read.savedAtMillis)
        assertFalse("toString carries no content", read.toString().contains("xxx"))
    }

    @Test fun codecRejectsAnotherVersionAnotherKeyAndCorruptBytes() {
        val bytes = ThreadDiskCodec.encode(window("hello"))!!
        assertNull(ThreadDiskCodec.decode(bytes, "other", "t"))
        assertNull(ThreadDiskCodec.decode(bytes, "env", "other"))
        val future = """{"version":${ThreadDiskCodec.VERSION + 1},"environmentId":"env","threadId":"t","projection":{}}"""
        assertNull(ThreadDiskCodec.decode(gzip(future), "env", "t"))
        val old = """{"version":"1","environmentId":"env","threadId":"t","projection":{}}"""
        assertNull("A string version is not a version", ThreadDiskCodec.decode(gzip(old), "env", "t"))
        assertNull(ThreadDiskCodec.decode(gzip("""{"version":${ThreadDiskCodec.VERSION},"environmentId":"env","threadId":"t"}"""), "env", "t"))
        assertNull(ThreadDiskCodec.decode(bytes.copyOf(bytes.size / 2), "env", "t"))
        assertNull(ThreadDiskCodec.decode(byteArrayOf(1, 2, 3), "env", "t"))
        assertNull(ThreadDiskCodec.decode(gzip("not json"), "env", "t"))
        // Unknown fields are ignored, so additive changes keep old files readable.
        val extra = """{"version":${ThreadDiskCodec.VERSION},"environmentId":"env","threadId":"t","savedAtMillis":5,"future":1,"projection":{"a":1}}"""
        assertEquals(JsonObject(mapOf("a" to JsonPrimitive(1))), ThreadDiskCodec.decode(gzip(extra), "env", "t")!!.projection)
    }

    @Test fun codecSkipsWindowsOverTheCapAndNeverInflatesPastIt() {
        assertNull(ThreadDiskCodec.encode(window("y".repeat(2_000)), maxJsonBytes = 1_000))
        val bytes = ThreadDiskCodec.encode(window("y".repeat(2_000)))!!
        assertNull("A file inflating past the cap is unusable", ThreadDiskCodec.decode(bytes, "env", "t", maxJsonBytes = 1_000))
    }

    @Test fun aBurstOfDeltasIsWrittenOnceAfterItSettles() = test {
        val store = MemoryThreadDiskStore()
        val cache = ThreadDiskCache(store, scope, quietMillis = 150, maxWaitMillis = 60_000)
        var current = window("0")
        repeat(200) { i -> current = window("delta $i"); cache.changed("env", "t") { current }; if (i % 20 == 0) delay(5) }
        assertEquals("Nothing is written while deltas keep coming", 0L, store.writes.get())
        withTimeout(5_000) { while (store.writes.get() == 0L) delay(20) }
        delay(400)
        assertEquals(1L, store.writes.get())
        assertEquals(projection("delta 199"), store.entries.getValue("env" to "t").projection)
    }

    @Test fun aLongStreamIsWrittenAtTheMaximumWait() = test {
        val store = MemoryThreadDiskStore()
        val cache = ThreadDiskCache(store, scope, quietMillis = 200, maxWaitMillis = 300)
        val started = System.nanoTime()
        while (System.nanoTime() - started < 1_100_000_000L) { cache.changed("env", "t") { window("streaming") }; delay(20) }
        val writes = store.writes.get()
        assertTrue("A stream that never pauses is still written ($writes)", writes >= 1)
        // Equal windows are not written again, so a long stream of the same content writes once.
        assertEquals(1L, writes)
    }

    @Test fun flushWritesAtOnceAndFlushAllWritesEveryPendingThread() = test {
        val store = MemoryThreadDiskStore()
        val cache = ThreadDiskCache(store, scope, quietMillis = 60_000, maxWaitMillis = 60_000)
        cache.changed("env", "a") { window("a", thread = "a") }
        cache.changed("env", "b") { window("b", thread = "b") }
        cache.flush("env", "a").join()
        assertEquals(setOf("env" to "a"), store.entries.keys)
        cache.flushAll().join()
        assertEquals(setOf("env" to "a", "env" to "b"), store.entries.keys)
        cache.flush("env", "a").join()
        assertEquals("Nothing pending: nothing written", 2L, store.writes.get())
    }

    @Test fun anUnchangedWindowIsNotWrittenAgainAndAReadCountsAsWritten() = test {
        val store = MemoryThreadDiskStore()
        val cache = ThreadDiskCache(store, scope, quietMillis = 60_000)
        cache.changed("env", "t") { window("same") }; cache.flush("env", "t").join()
        cache.changed("env", "t") { window("same") }; cache.flush("env", "t").join()
        assertEquals(1L, store.writes.get())
        val fresh = ThreadDiskCache(store, scope, quietMillis = 60_000)
        assertEquals(projection("same"), fresh.read("env", "t")!!.projection)
        fresh.changed("env", "t") { window("same") }; fresh.flush("env", "t").join()
        assertEquals("A revisit of an unchanged thread writes nothing", 1L, store.writes.get())
    }

    @Test fun wipeAndRetainOnlyDropPendingAndStoredEntriesAndUnsavedMachinesAreNeverWritten() = test {
        val store = MemoryThreadDiskStore()
        val saved = mutableSetOf("env", "other")
        val cache = ThreadDiskCache(store, scope, persistable = { it in saved }, quietMillis = 60_000)
        cache.changed("env", "t") { window("kept") }; cache.flush("env", "t").join()
        cache.changed("other", "t") { window("other", env = "other") }; cache.flush("other", "t").join()
        cache.changed("env", "u") { window("pending", thread = "u") }
        cache.wipe("env")
        cache.flushAll().join()
        assertEquals(setOf("other" to "t"), store.entries.keys)
        assertNull(cache.read("env", "t"))
        cache.retainOnly(emptySet())
        assertTrue(store.entries.isEmpty())
        saved.clear()
        cache.changed("env", "t") { window("unsaved") }; cache.flush("env", "t").join()
        assertTrue(store.entries.isEmpty())
    }

    @Test fun aWriteCapturedBeforeAForgetNeverCommits() = test {
        val store = MemoryThreadDiskStore()
        val ticket = store.ticket("env")
        store.deleteEnvironment("env")
        assertFalse(store.write(window("late"), ticket))
        assertFalse(store.valid("env", ticket))
        val newer = store.ticket("env"); val older = ThreadDiskTicket(newer.epoch, newer.revision - 1)
        assertTrue(store.write(window("new"), newer))
        assertFalse("An older capture never overwrites a newer one", store.write(window("old"), older))
        assertEquals(projection("new"), store.entries.getValue("env" to "t").projection)
    }

    @Test fun closeFlushesAndThenIgnoresChanges() = test {
        val store = MemoryThreadDiskStore()
        val cache = ThreadDiskCache(store, scope, quietMillis = 60_000)
        cache.changed("env", "t") { window("last") }
        cache.close().join()
        assertEquals(1L, store.writes.get())
        cache.changed("env", "t") { window("after close") }
        cache.flushAll().join()
        assertEquals(1L, store.writes.get())
    }

    @Test fun anEvictedThreadIsWrittenAgainEvenUnchanged() = test {
        val store = MemoryThreadDiskStore()
        val cache = ThreadDiskCache(store, scope, quietMillis = 60_000)
        cache.changed("env", "t") { window("same") }; cache.flush("env", "t").join()
        store.evict("env", "t")
        cache.changed("env", "t") { window("same") }; cache.flush("env", "t").join()
        assertEquals(2L, store.writes.get())
        assertEquals(projection("same"), store.entries["env" to "t"]!!.projection)
    }

    @Test fun aDeletedThreadDropsItsPendingAndStoredWindowAndCapturesTakenBefore() = test {
        val store = MemoryThreadDiskStore()
        val cache = ThreadDiskCache(store, scope, quietMillis = 60_000)
        cache.changed("env", "t") { window("stored") }; cache.flush("env", "t").join()
        cache.changed("env", "u") { window("kept", thread = "u") }; cache.flush("env", "u").join()
        cache.changed("env", "t") { window("pending") }
        val early = store.ticket("env")
        cache.delete("env", "t")
        cache.flushAll().join()
        assertEquals(setOf("env" to "u"), store.entries.keys)
        assertFalse(store.write(window("late"), early))
        // Recreated with the same content: it is not taken for already written.
        cache.changed("env", "t") { window("stored") }; cache.flush("env", "t").join()
        assertTrue(("env" to "t") in store.entries)
        cache.retainThreads("env", setOf("u"))
        assertEquals(setOf("env" to "u"), store.entries.keys)
    }

    @Test fun aRetainRejectsEarlierCapturesOfDroppedThreadsThisProcessNeverWrote() = test {
        val store = MemoryThreadDiskStore()
        val cache = ThreadDiskCache(store, scope)
        // Captured before the authoritative list left "gone" out, and still in flight when the retain ran.
        val early = store.ticket("env")
        cache.retainThreads("env", setOf("kept"))
        assertFalse(store.write(window("late", thread = "gone"), early))
        assertTrue(store.write(window("kept", thread = "kept"), early))
        assertTrue(store.entries.keys == setOf("env" to "kept"))
        // A capture taken after the retain is a thread created since: it commits.
        assertTrue(store.write(window("new", thread = "gone"), store.ticket("env")))
    }

    @Test fun retainsRunInTheOrderTheyWereQueued() = test {
        val store = MemoryThreadDiskStore()
        store.retainDelays = mapOf(setOf("a") to 300L)
        val cache = ThreadDiskCache(store, scope)
        val older = cache.queueRetainThreads("env", setOf("a"))
        val newer = cache.queueRetainThreads("env", setOf("a", "b"))
        newer.join()
        assertTrue(older.isCompleted)
        assertEquals(listOf(setOf("a"), setOf("a", "b")), store.retained.toList())
        // Written after the newer list: no older list lands after it and deletes it.
        cache.changed("env", "b") { window("b", thread = "b") }; cache.flush("env", "b").join()
        assertTrue(("env" to "b") in store.entries)
    }

    @Test fun fetchedToolBodiesAreNotPersisted() {
        val base = buildJsonObject {
            put("turnItems", buildJsonArray { add(buildJsonObject { put("id", "a"); put("type", "command_execution"); put("status", "completed"); put("outputOmitted", true) }) })
        }
        val full = buildJsonObject { put("id", "a"); put("type", "command_execution"); put("status", "completed"); put("output", "fetched body") }
        val hydrated = hydrateActivityProjection(base, "a", full)
        assertTrue(hydrated.toString().contains("fetched body"))
        assertEquals(base, withoutFetchedDetails(hydrated))
        // Kept across a refresh that repeats the stripped item, and still dropped from what is persisted.
        val refreshed = retainHydratedActivities(base, hydrated)
        assertTrue(refreshed.toString().contains("fetched body"))
        assertEquals(base, withoutFetchedDetails(refreshed))
        assertSame(base, withoutFetchedDetails(base))
    }
}
