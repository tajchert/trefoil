package com.tajchert.trefoil.core.session

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * How long selecting a thread waits for its on-disk window before showing the selection without it. A cached 400-turn
 * window reads, decrypts, inflates and parses in tens of milliseconds; a stalled Keystore or disk never holds the open up.
 */
internal const val DISK_SEED_WAIT_MS = 400L

/**
 * One opened thread's last known window as the client derived it ([ThreadProjectionCache]'s projection), kept on disk so
 * a revisit (also offline or after a cold start) paints at once. Never live: it is shown read-only until the thread's own
 * stream answers, and the live snapshot always replaces it. Holds conversation content: implementations store it
 * encrypted and never log it.
 */
class CachedThreadWindow(
    val environmentId: String,
    val threadId: String,
    val projection: JsonObject,
    val savedAtMillis: Long,
) {
    override fun toString() = "CachedThreadWindow(savedAtMillis=$savedAtMillis)"
}

/** When a [CachedThreadWindow] was captured: its environment's invalidation [epoch] and a process-wide [revision]. */
data class ThreadDiskTicket(val epoch: Long, val revision: Long)

/**
 * Process-wide ordering of thread cache writes, like [ShellCacheSequencer] but per (environment, thread): a write commits
 * only when no delete of its environment came after its capture and no later capture of the same thread was committed.
 * Stores call [mayCommit] and [committed] under the lock that guards their files.
 */
class ThreadDiskSequencer {
    private val lock = Any()
    private var counter = 0L
    private val epochs = mutableMapOf<String, Long>()
    private val committedRevisions = mutableMapOf<Pair<String, String>, Long>()
    /**
     * Per environment, the revision of its latest [invalidateThreadsExcept] and the threads it kept: a capture of any other
     * thread taken before it never commits, also one of a thread this process never wrote (no committed revision to raise).
     */
    private val retains = mutableMapOf<String, Pair<Long, Set<String>>>()

    /** No retain of [environmentId] since [ticket] dropped [threadId]. Caller holds [lock]. */
    private fun retained(environmentId: String, threadId: String, ticket: ThreadDiskTicket) =
        retains[environmentId]?.let { (revision, keep) -> threadId in keep || ticket.revision > revision } ?: true

    fun ticket(environmentId: String): ThreadDiskTicket = synchronized(lock) { ThreadDiskTicket(epochs.getOrPut(environmentId) { 0L }, ++counter) }

    fun valid(environmentId: String, ticket: ThreadDiskTicket): Boolean = synchronized(lock) { epochs[environmentId] == ticket.epoch }

    fun mayCommit(environmentId: String, threadId: String, ticket: ThreadDiskTicket): Boolean = synchronized(lock) {
        epochs[environmentId] == ticket.epoch && ticket.revision > (committedRevisions[environmentId to threadId] ?: 0L) &&
            retained(environmentId, threadId, ticket)
    }

    /** Neither [environmentId] nor this thread was deleted, and no later capture of it committed, since [ticket]. */
    fun valid(environmentId: String, threadId: String, ticket: ThreadDiskTicket): Boolean = synchronized(lock) {
        epochs[environmentId] == ticket.epoch && ticket.revision >= (committedRevisions[environmentId to threadId] ?: 0L) &&
            retained(environmentId, threadId, ticket)
    }

    fun committed(environmentId: String, threadId: String, ticket: ThreadDiskTicket) = synchronized(lock) {
        committedRevisions[environmentId to threadId] = ticket.revision
    }

    /** One thread was deleted: captures taken before now never commit. */
    fun invalidate(environmentId: String, threadId: String) = synchronized(lock) {
        committedRevisions[environmentId to threadId] = ++counter; Unit
    }

    /** Threads of [environmentId] outside [keep] were deleted: their earlier captures never commit. */
    fun invalidateThreadsExcept(environmentId: String, keep: Set<String>) = synchronized(lock) {
        committedRevisions.keys.filter { it.first == environmentId && it.second !in keep }.forEach { committedRevisions[it] = ++counter }
        retains[environmentId] = ++counter to keep.toSet()
    }

    fun invalidate(environmentId: String) = synchronized(lock) {
        epochs[environmentId] = ++counter; committedRevisions.keys.removeAll { it.first == environmentId }; retains.remove(environmentId); Unit
    }

    fun invalidateAllExcept(keep: Set<String>) = synchronized(lock) {
        epochs.keys.toList().filter { it !in keep }.forEach { invalidate(it) }
    }
}

/**
 * Local storage of [CachedThreadWindow]s, one entry per (environment, thread), bounded as a least recently used set by
 * entry count and stored bytes (implemented encrypted in the app). One instance per process. Content never reaches logs,
 * exception messages or file names.
 */
interface ThreadDiskStore {
    fun ticket(environmentId: String): ThreadDiskTicket
    fun valid(environmentId: String, ticket: ThreadDiskTicket): Boolean
    /** [ThreadDiskSequencer.valid] for one thread: nothing deleted it or committed a later capture since [ticket]. */
    fun valid(environmentId: String, threadId: String, ticket: ThreadDiskTicket): Boolean
    /** Whether an entry is stored (it may have been evicted or deleted since this process wrote it). */
    suspend fun contains(environmentId: String, threadId: String): Boolean
    /** The stored entry (now the most recently used), or null when there is none or it is unusable (deleted then). */
    suspend fun read(environmentId: String, threadId: String): CachedThreadWindow?
    /**
     * Replaces the entry when [ticket] may still commit, then evicts least recently used entries over the budget; returns
     * whether it was written. One the codec rejects as too large deletes the older entry, which would paint stale.
     */
    suspend fun write(window: CachedThreadWindow, ticket: ThreadDiskTicket): Boolean
    /** Deletes [threadId]'s entry (the thread was deleted); writes captured before it never commit. */
    suspend fun delete(environmentId: String, threadId: String)
    /** Deletes the entries of [environmentId] for threads outside [threadIds] (an authoritative list of its threads). */
    suspend fun retainThreads(environmentId: String, threadIds: Set<String>)
    /** Deletes every entry of [environmentId]; writes captured before it never commit. */
    suspend fun deleteEnvironment(environmentId: String)
    /** Deletes every entry of environments other than [environmentIds], like [deleteEnvironment]. */
    suspend fun retainOnly(environmentIds: Set<String>)
}

/**
 * The versioned file format of a [CachedThreadWindow]: gzip of JSON `{version, environmentId, threadId, savedAtMillis,
 * projection}`. The projection is the client's own decoded shape (payload opt-ins already undone, see [ThreadWire]),
 * which [threadPresentation] reads tolerantly; bump [VERSION] when that decoded shape changes incompatibly. A file of
 * another version, for another key, larger than [MAX_JSON_BYTES] once inflated, or that does not parse decodes to null.
 */
object ThreadDiskCodec {
    const val VERSION = 1
    /** Larger windows are not cached (T3 mobile `THREAD_CACHE_MAX_JSON_LENGTH`, 4 MiB); also the inflate limit. */
    const val MAX_JSON_BYTES = 4 * 1024 * 1024

    private val json = Json { ignoreUnknownKeys = true }

    /** The gzipped entry, or null when its JSON exceeds [maxJsonBytes]. */
    fun encode(window: CachedThreadWindow, maxJsonBytes: Int = MAX_JSON_BYTES): ByteArray? {
        val text = json.encodeToString(JsonObject.serializer(), buildJsonObject {
            put("version", VERSION); put("environmentId", window.environmentId); put("threadId", window.threadId)
            put("savedAtMillis", window.savedAtMillis); put("projection", window.projection)
        }).encodeToByteArray()
        if (text.size > maxJsonBytes) return null
        val out = ByteArrayOutputStream(text.size / 4 + 64)
        GZIPOutputStream(out).use { it.write(text) }
        return out.toByteArray()
    }

    /** Never throws: anything unreadable is null, and no part of the content goes into an exception or log. */
    fun decode(bytes: ByteArray, environmentId: String, threadId: String, maxJsonBytes: Int = MAX_JSON_BYTES): CachedThreadWindow? = try {
        val text = inflateAtMost(bytes, maxJsonBytes)
        val element = text?.let { json.parseToJsonElement(it.decodeToString()) as? JsonObject }
        val version = (element?.get("version") as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
        val projection = element?.get("projection") as? JsonObject
        val savedAt = (element?.get("savedAtMillis") as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull ?: 0L
        if (element == null || version != VERSION || projection == null) null
        else if ((element["environmentId"] as? JsonPrimitive)?.content != environmentId || (element["threadId"] as? JsonPrimitive)?.content != threadId) null
        else CachedThreadWindow(environmentId, threadId, projection, savedAt)
    } catch (_: Exception) { null }

    /** The inflated bytes, or null past [limit] (a corrupt or hostile file never becomes one large allocation). */
    private fun inflateAtMost(bytes: ByteArray, limit: Int): ByteArray? {
        GZIPInputStream(ByteArrayInputStream(bytes)).use { input ->
            val out = ByteArrayOutputStream(minOf(limit, bytes.size * 6 + 64))
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) return out.toByteArray()
                if (out.size() + read > limit) return null
                out.write(buffer, 0, read)
            }
        }
    }
}

/**
 * Writes opened threads to [store] off the caller's thread, debounced per thread: [changed] marks a thread's window
 * changed, and its write runs once the thread has been quiet for [quietMillis] (a streaming turn changes it every frame
 * and is written after it settles), or at the latest [maxWaitMillis] after the first unwritten change. [flush] writes at
 * once (the thread was left), [flushAll] writes every pending thread (background, disconnect, close). The window is taken
 * by the capture given to the latest [changed] when the write runs, so the newest state is written once. A window equal
 * to what this cache last wrote or read is not written again. [persistable] says whether an environment may be stored at
 * all (saved machines only). Failures are dropped: the cache is an optimization and never fails the app.
 */
class ThreadDiskCache(
    private val store: ThreadDiskStore,
    private val scope: CoroutineScope,
    private val persistable: (String) -> Boolean = { true },
    private val quietMillis: Long = 2_000,
    private val maxWaitMillis: Long = 30_000,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private class Pending(val firstAt: Long) {
        var lastAt = firstAt
        var capture: () -> CachedThreadWindow? = { null }
        var job: Job? = null
    }

    private val lock = Any()
    private val pending = mutableMapOf<Pair<String, String>, Pending>()
    /**
     * Content hash of the window last written or read per thread (least recently used first, bounded past any store's
     * entries). A match skips a write only while the store still holds the entry, so an evicted thread is written again.
     */
    private val written = object : LinkedHashMap<Pair<String, String>, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<String, String>, String>?) = size > MAX_REMEMBERED
    }
    private var closed = false

    /** [threadId]'s window changed; [capture] returns it (or null when it must not be stored) when the write runs. */
    fun changed(environmentId: String, threadId: String, capture: () -> CachedThreadWindow?) = synchronized(lock) {
        if (closed) return@synchronized
        val key = environmentId to threadId
        val now = clock()
        val entry = pending.getOrPut(key) { Pending(now) }
        entry.lastAt = now
        entry.capture = capture
        if (entry.job?.isActive != true) entry.job = scope.launch {
            while (true) {
                val wait = synchronized(lock) {
                    val current = pending[key] ?: return@launch
                    if (current !== entry) return@launch
                    minOf(current.lastAt + quietMillis, current.firstAt + maxWaitMillis) - clock()
                }
                if (wait <= 0) break
                delay(wait)
            }
            val take = synchronized(lock) { if (pending[key] === entry) pending.remove(key) else null } ?: return@launch
            write(key, take.capture)
        }
    }

    /** Writes [threadId]'s pending change now, if any; returns the write's job. */
    fun flush(environmentId: String, threadId: String): Job {
        val take = synchronized(lock) { pending.remove(environmentId to threadId)?.also { it.job?.cancel() } }
            ?: return Job().apply { complete() }
        return persistNow(environmentId to threadId, take.capture)
    }

    /** Writes every pending change now; returns a job that completes when they are written. */
    fun flushAll(): Job {
        val taken = synchronized(lock) { pending.toMap().also { pending.clear() } }
        taken.values.forEach { it.job?.cancel() }
        val jobs = taken.map { (key, entry) -> persistNow(key, entry.capture) }
        return scope.launch { jobs.joinAll() }
    }

    /** Flushes everything pending, then takes no more changes: the owner is going away. */
    fun close(): Job {
        val job = flushAll()
        synchronized(lock) { closed = true }
        return job
    }

    /** Reads [threadId]'s stored window, remembering it as written so an unchanged revisit is not written back. */
    suspend fun read(environmentId: String, threadId: String): CachedThreadWindow? {
        if (!persistable(environmentId)) return null
        val key = environmentId to threadId
        val ticket = store.ticket(environmentId)
        val window = try { store.read(environmentId, threadId) } catch (error: CancellationException) { throw error } catch (_: Exception) { null }
        if (window == null) { synchronized(lock) { written.remove(key) }; return null }
        val hash = contentHash(window.projection)
        // Checked in the same section that records it: a delete clears [written] after its store call too (see [forget]).
        synchronized(lock) {
            if (!store.valid(environmentId, threadId, ticket)) return null
            written[key] = hash
        }
        return window
    }

    /** Removes every stored thread of [environmentId]; pending and running writes for it are dropped. */
    suspend fun wipe(environmentId: String) = forget({ it.first == environmentId }) { store.deleteEnvironment(environmentId) }

    /** Removes every stored thread of environments other than [environmentIds]. */
    suspend fun retainOnly(environmentIds: Set<String>) = forget({ it.first !in environmentIds }) { store.retainOnly(environmentIds) }

    /** Removes [threadId]'s stored window: the thread was deleted. */
    suspend fun delete(environmentId: String, threadId: String) = forget({ it == environmentId to threadId }) { store.delete(environmentId, threadId) }

    private class Retain(val environmentId: String, val threadIds: Set<String>, val done: CompletableJob)
    /** Retains run one at a time in the order they were asked for: an older list never lands after a newer one. */
    private val retains = Channel<Retain>(Channel.UNLIMITED)
    private val retainWorker by lazy {
        scope.launch {
            for (retain in retains) try {
                forget({ it.first == retain.environmentId && it.second !in retain.threadIds }) { store.retainThreads(retain.environmentId, retain.threadIds) }
            } finally { retain.done.complete() }
        }
    }

    /**
     * Queues the removal of [environmentId]'s stored threads missing from [threadIds], an authoritative (complete) list of
     * its threads, behind every retain queued before it; returns a job that completes once it ran.
     */
    fun queueRetainThreads(environmentId: String, threadIds: Set<String>): Job {
        val done = Job()
        retainWorker.start()
        if (retains.trySend(Retain(environmentId, threadIds.toSet(), done)).isFailure) done.complete()
        return done
    }

    /** [queueRetainThreads], waiting until it ran. */
    suspend fun retainThreads(environmentId: String, threadIds: Set<String>) = queueRetainThreads(environmentId, threadIds).join()

    /**
     * Drops pending writes and remembered hashes of the keys [matches] selects, runs [delete], then drops the hashes again:
     * a read or write that recorded one while [delete] ran was valid before the store invalidated it.
     */
    private suspend fun forget(matches: (Pair<String, String>) -> Boolean, delete: suspend () -> Unit) {
        synchronized(lock) {
            pending.keys.filter(matches).forEach { pending.remove(it)?.job?.cancel() }
            written.keys.removeAll(matches)
        }
        attempt { delete() }
        synchronized(lock) { written.keys.removeAll(matches) }
    }

    /** Captures now (the ticket first, so a delete between them invalidates it) and writes on [scope]. */
    private fun persistNow(key: Pair<String, String>, capture: () -> CachedThreadWindow?): Job {
        if (!persistable(key.first)) return Job().apply { complete() }
        val ticket = store.ticket(key.first)
        val window = try { capture() } catch (_: Exception) { null } ?: return Job().apply { complete() }
        return scope.launch { persist(window, ticket) }
    }

    private suspend fun write(key: Pair<String, String>, capture: () -> CachedThreadWindow?) {
        if (!persistable(key.first)) return
        val ticket = store.ticket(key.first)
        val window = try { capture() } catch (_: Exception) { null } ?: return
        persist(window, ticket)
    }

    private suspend fun persist(window: CachedThreadWindow, ticket: ThreadDiskTicket) {
        val env = window.environmentId; val thread = window.threadId
        val key = env to thread
        val hash = contentHash(window.projection)
        val last = synchronized(lock) { written[key] }
        var present = false
        if (last == hash && attempt { present = store.contains(env, thread) } && present) return
        var stored = false
        if (attempt { stored = store.write(window, ticket) } && stored) synchronized(lock) {
            if (store.valid(env, thread, ticket)) written[key] = hash
        }
    }

    private companion object {
        /** Hashes remembered; more than any store keeps, so only threads long gone from disk are forgotten. */
        const val MAX_REMEMBERED = 64

        /** SHA-256 of [projection]'s JSON: equal windows hash equal, and no content is kept. */
        fun contentHash(projection: JsonObject): String =
            MessageDigest.getInstance("SHA-256").digest(projection.toString().encodeToByteArray()).joinToString("") { "%02x".format(it) }
    }

    private suspend fun attempt(block: suspend () -> Unit): Boolean = try { block(); true }
    catch (error: CancellationException) { throw error } catch (_: Exception) { false }
}
