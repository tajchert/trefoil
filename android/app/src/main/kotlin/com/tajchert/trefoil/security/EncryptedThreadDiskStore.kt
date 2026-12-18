package com.tajchert.trefoil.security

import android.content.Context
import android.util.AtomicFile
import com.tajchert.trefoil.core.session.CachedThreadWindow
import com.tajchert.trefoil.core.session.ThreadDiskCodec
import com.tajchert.trefoil.core.session.ThreadDiskSequencer
import com.tajchert.trefoil.core.session.ThreadDiskStore
import com.tajchert.trefoil.core.session.ThreadDiskTicket
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.security.MessageDigest
import javax.crypto.AEADBadTagException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Encrypted on-disk copies of opened threads (their last known window: messages, tool output, titles): one [AtomicFile]
 * per (environment, thread) in `noBackupFilesDir/thread-cache.v1/<sha256(environment)>/<sha256(thread)>.bin`, holding a
 * [SecretEnvelope] of the gzipped [ThreadDiskCodec] JSON under its own Keystore AES-GCM key ([ShellCacheCipher], the
 * [EnvironmentVault] pattern adapted from Flocket's KeystoreSecretCipher, Apache-2.0). The AAD binds each file to its
 * environment and thread, so a file moved to another name does not open.
 *
 * Bounded as one least recently used set across environments by [maxEntries] files and [maxTotalBytes] stored bytes;
 * reads and writes make an entry the most recent (file modification time, so the order survives a restart). Defaults:
 * 20 threads (more than a day's working set; the memory cache keeps 12) and 8 MiB on disk, which at the 5-10x gzip ratio
 * of transcript JSON holds 20 windows of 2-4 MiB JSON each, and one entry never exceeds [ThreadDiskCodec.MAX_JSON_BYTES]
 * before compression. A corrupt file, one past the cap, of another version or for another key is deleted and reads as
 * null; a Keystore or I/O failure reads as null and keeps the file. Writes commit only under a [ThreadDiskTicket] its
 * [ThreadDiskSequencer] still accepts, checked under the same lock as the files; the process shares one instance ([get]).
 * Never logs, and no content reaches a file name or exception message.
 */
class EncryptedThreadDiskStore internal constructor(
    directory: () -> File,
    private val cipher: ShellCacheCipher,
    private val maxEntries: Int = MAX_ENTRIES,
    private val maxTotalBytes: Long = MAX_TOTAL_BYTES,
    private val maxJsonBytes: Int = ThreadDiskCodec.MAX_JSON_BYTES,
    private val clock: () -> Long = System::currentTimeMillis,
) : ThreadDiskStore {
    internal constructor(dir: File, cipher: ShellCacheCipher, maxEntries: Int = MAX_ENTRIES, maxTotalBytes: Long = MAX_TOTAL_BYTES,
        maxJsonBytes: Int = ThreadDiskCodec.MAX_JSON_BYTES, clock: () -> Long = System::currentTimeMillis) :
        this({ dir }, cipher, maxEntries, maxTotalBytes, maxJsonBytes, clock)

    companion object {
        const val MAX_ENTRIES = 20
        const val MAX_TOTAL_BYTES = 8L * 1024 * 1024
        private val LOCK = Any()
        /** Last modification time handed out (under [LOCK]), so touches stay strictly ordered within a process. */
        private var lastStamp = 0L
        private val KEY = ProcessKeyCache { keystoreKey("trefoil.thread-cache.v1") }
        /** Version byte, GCM nonce and tag around the ciphertext ([SecretEnvelope]). */
        private const val ENVELOPE_OVERHEAD = 1 + 12 + 16
        @Volatile private var shared: EncryptedThreadDiskStore? = null

        /** The process-wide store; nothing touches the disk or the Keystore until its first operation. */
        fun get(context: Context): EncryptedThreadDiskStore = shared ?: synchronized(LOCK) {
            val app = context.applicationContext
            shared ?: EncryptedThreadDiskStore({ File(app.noBackupFilesDir, "thread-cache.v1") }, ShellCacheCipher(KEY)).also { shared = it }
        }

        internal fun hash(value: String): String =
            MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray()).joinToString("") { "%02x".format(it) }

        private fun aad(environmentId: String, threadId: String) = "trefoil.thread-cache.v1:$environmentId\u0000$threadId".encodeToByteArray()
    }

    private val dir: File by lazy(directory)
    private val sequencer = ThreadDiskSequencer()

    internal fun environmentDir(environmentId: String) = File(dir, hash(environmentId))
    internal fun entryFile(environmentId: String, threadId: String) = File(environmentDir(environmentId), hash(threadId) + ".bin")

    override fun ticket(environmentId: String) = sequencer.ticket(environmentId)
    override fun valid(environmentId: String, ticket: ThreadDiskTicket) = sequencer.valid(environmentId, ticket)
    override fun valid(environmentId: String, threadId: String, ticket: ThreadDiskTicket) = sequencer.valid(environmentId, threadId, ticket)

    override suspend fun contains(environmentId: String, threadId: String): Boolean =
        withContext(Dispatchers.IO) { entryFile(environmentId, threadId).isFile }

    override suspend fun read(environmentId: String, threadId: String): CachedThreadWindow? = withContext(Dispatchers.IO) {
        val target = entryFile(environmentId, threadId)
        // Only the file read holds the lock; authentication and parsing run beside other threads' reads and writes.
        val (bytes, stamp) = synchronized(LOCK) {
            seed()
            val stamp = target.lastModified()
            // The read stops past the cap: an oversized file never becomes one allocation before authentication.
            // Gzip may grow incompressible JSON by a fraction of a percent, hence the slack.
            val bytes = try { AtomicFile(target).openRead().use { readAtMost(it, maxJsonBytes + maxJsonBytes / 64 + 1024 + ENVELOPE_OVERHEAD) } }
                catch (_: FileNotFoundException) { return@withContext null } catch (_: Exception) { return@withContext null }
            if (bytes == null) { AtomicFile(target).delete(); return@withContext null }
            bytes to stamp
        }
        val plaintext = try { cipher.open(bytes, aad(environmentId, threadId)) }
            catch (_: IllegalArgumentException) { null }
            catch (_: AEADBadTagException) { null }
            // The Keystore may be briefly unavailable: keep the file for the next open.
            catch (_: Exception) { return@withContext null }
        val window = plaintext?.let { ThreadDiskCodec.decode(it, environmentId, threadId, maxJsonBytes) }
        synchronized(LOCK) {
            // A write (or delete) since the read replaced the file: its result stands, recency included.
            if (target.lastModified() == stamp) { if (window == null) AtomicFile(target).delete() else touch(target) }
        }
        window
    }

    override suspend fun write(window: CachedThreadWindow, ticket: ThreadDiskTicket): Boolean = withContext(Dispatchers.IO) {
        val env = window.environmentId; val thread = window.threadId
        if (!sequencer.mayCommit(env, thread, ticket)) return@withContext false
        // Encoding, compression and sealing run outside the lock; the ticket is checked again under it.
        val encoded = ThreadDiskCodec.encode(window, maxJsonBytes)
        val sealed = encoded?.let { cipher.seal(it, aad(env, thread)) }
        synchronized(LOCK) {
            if (!sequencer.mayCommit(env, thread, ticket)) return@synchronized false
            seed()
            val target = entryFile(env, thread)
            val file = AtomicFile(target)
            // Too large to keep: the older copy would paint stale on the next open, so it goes too (as in T3 mobile).
            if (sealed == null || sealed.size > maxTotalBytes) { file.delete(); return@synchronized false }
            target.parentFile?.mkdirs()
            val stream = file.startWrite()
            try { stream.write(sealed); file.finishWrite(stream) } catch (e: Exception) { file.failWrite(stream); throw e }
            // finishWrite logs and returns when its rename fails, leaving the old file: then nothing was stored.
            val committed = try { target.readBytes().contentEquals(sealed) } catch (_: Exception) { false }
            if (!committed) return@synchronized false
            sequencer.committed(env, thread, ticket)
            touch(target)
            evict(keep = target)
            true
        }
    }

    override suspend fun delete(environmentId: String, threadId: String) = withContext(Dispatchers.IO) {
        synchronized(LOCK) { sequencer.invalidate(environmentId, threadId); AtomicFile(entryFile(environmentId, threadId)).delete() }
    }

    override suspend fun retainThreads(environmentId: String, threadIds: Set<String>) = withContext(Dispatchers.IO) {
        synchronized(LOCK) {
            sequencer.invalidateThreadsExcept(environmentId, threadIds)
            val keep = threadIds.mapTo(HashSet()) { hash(it) }
            environmentDir(environmentId).listFiles()?.forEach { if (it.name.substringBefore('.') !in keep) it.delete() }
            Unit
        }
    }

    override suspend fun deleteEnvironment(environmentId: String) = withContext(Dispatchers.IO) {
        synchronized(LOCK) { sequencer.invalidate(environmentId); environmentDir(environmentId).deleteRecursively(); Unit }
    }

    override suspend fun retainOnly(environmentIds: Set<String>) = withContext(Dispatchers.IO) {
        synchronized(LOCK) {
            sequencer.invalidateAllExcept(environmentIds)
            val keep = environmentIds.mapTo(HashSet()) { hash(it) }
            dir.listFiles()?.forEach { if (it.name !in keep) it.deleteRecursively() }
            Unit
        }
    }

    /** Whether [lastStamp] has been raised past this directory's newest entry (the wall clock may have moved back since). */
    private var seeded = false

    private fun files() = dir.listFiles().orEmpty().filter { it.isDirectory }.flatMap { env -> env.listFiles().orEmpty().toList() }.filter { it.isFile }

    /**
     * First use in this process: raises [lastStamp] past the newest entry, so a clock set back across a restart does not
     * make new touches older than old ones, and sweeps temporary `.new`/`.bak` files a crash left behind (no write is
     * running: they are written only under [LOCK]). Caller holds [LOCK].
     */
    private fun seed() {
        if (seeded) return
        seeded = true
        files().forEach { file ->
            if (file.name.endsWith(".bin")) lastStamp = maxOf(lastStamp, file.lastModified()) else file.delete()
        }
    }

    /**
     * Marks [file] most recently used; the order is the files' modification times, strictly increasing within a process.
     * When the file system refuses the time, the entry keeps the time its last write gave it (it ages sooner, nothing else).
     * Caller holds [LOCK].
     */
    private fun touch(file: File) {
        lastStamp = maxOf(clock(), lastStamp + 1)
        if (!file.setLastModified(lastStamp)) lastStamp = maxOf(lastStamp, file.lastModified())
    }

    /**
     * Deletes the least recently used entries until at most [maxEntries] remain within [maxTotalBytes]; [keep] (just
     * written) stays. Every file in the cache counts (a stray file the sweep missed too); deleting one through
     * [AtomicFile] also removes its backup. Caller holds [LOCK].
     */
    private fun evict(keep: File) {
        val entries = files()
            .sortedWith(compareBy<File> { it.lastModified() }.thenBy { it.name })
            .toMutableList()
        var count = entries.size
        var bytes = entries.sumOf { it.length() }
        val iterator = entries.iterator()
        while ((count > maxEntries || bytes > maxTotalBytes) && iterator.hasNext()) {
            val victim = iterator.next()
            if (victim == keep) continue
            bytes -= victim.length(); count--
            AtomicFile(victim).delete()
            victim.parentFile?.takeIf { it.listFiles().isNullOrEmpty() }?.delete()
        }
    }

    /** All of [input], or null when it holds more than [limit] bytes. */
    private fun readAtMost(input: InputStream, limit: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) return out.toByteArray()
            if (out.size() + read > limit) return null
            out.write(buffer, 0, read)
        }
    }
}
