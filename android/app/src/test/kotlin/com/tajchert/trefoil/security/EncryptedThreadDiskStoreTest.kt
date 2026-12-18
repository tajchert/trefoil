package com.tajchert.trefoil.security

import com.tajchert.trefoil.core.session.CachedThreadWindow
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.KeyGenerator
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class EncryptedThreadDiskStoreTest {
    @get:Rule val timeout: Timeout = Timeout.seconds(120)
    private val dir = File(RuntimeEnvironment.getApplication().noBackupFilesDir, "thread-cache-test")
    /** A software AES key: Robolectric has no Android Keystore; the production store differs only in where the key lives. */
    private val keys = ProcessKeyCache { KeyGenerator.getInstance("AES").apply { init(256) }.generateKey() }
    private val cipher = ShellCacheCipher(keys)
    /** Each operation one second later, so the modification-time order is exact on every file system. */
    private val now = AtomicLong(1_700_000_000_000)
    private fun store(maxEntries: Int = 20, maxTotalBytes: Long = 8L * 1024 * 1024) =
        EncryptedThreadDiskStore(dir, cipher, maxEntries, maxTotalBytes, clock = { now.addAndGet(1_000) })

    @After fun cleanUp() { dir.deleteRecursively() }

    private fun window(thread: String, text: String = "Confidential reply in $thread", env: String = "env") = CachedThreadWindow(env, thread, buildJsonObject {
        put("messages", buildJsonArray { add(buildJsonObject { put("id", "m"); put("role", "assistant"); put("text", text) }) })
    }, 1_000)
    private fun test(block: suspend () -> Unit) = runBlocking { withTimeout(20_000) { block() } }
    private suspend fun EncryptedThreadDiskStore.put(entry: CachedThreadWindow) = write(entry, ticket(entry.environmentId))
    private fun allFiles() = dir.walkTopDown().filter { it.isFile }.toList()

    @Test fun roundTripIsEncryptedCompressedAndNamedWithoutContent() = test {
        val store = store()
        assertTrue(store.put(window("t")))
        assertEquals(window("t").projection, store.read("env", "t")!!.projection)
        val file = allFiles().single()
        val raw = file.readBytes().decodeToString(throwOnInvalidSequence = false)
        for (secret in listOf("Confidential", "reply", "\"env\"", "messages")) assertFalse("Plaintext on disk", raw.contains(secret))
        assertTrue(file.name.matches(Regex("[0-9a-f]{64}\\.bin")))
        assertTrue(file.parentFile!!.name.matches(Regex("[0-9a-f]{64}")))
        assertNull(store.read("env", "missing"))
    }

    @Test fun aFileMovedToAnotherThreadOrEnvironmentDoesNotOpenAndIsDeleted() = test {
        val store = store()
        store.put(window("t"))
        val target = store.entryFile("env", "u").apply { parentFile!!.mkdirs() }
        store.entryFile("env", "t").copyTo(target)
        assertNull(store.read("env", "u"))
        assertFalse(target.exists())
        assertNotNull(store.read("env", "t"))
    }

    @Test fun corruptAndOversizedFilesAreDeletedAndReadAsNull() = test {
        val store = store()
        store.put(window("t"))
        val file = store.entryFile("env", "t")
        val bytes = file.readBytes(); bytes[bytes.size - 3] = (bytes[bytes.size - 3].toInt() xor 1).toByte(); file.writeBytes(bytes)
        assertNull(store.read("env", "t")); assertFalse(file.exists())
        file.writeBytes(byteArrayOf(9, 9, 9))
        assertNull(store.read("env", "t")); assertFalse(file.exists())
        val small = EncryptedThreadDiskStore(dir, cipher, maxJsonBytes = 64)
        assertFalse("Over the JSON cap: not written", small.put(window("t")))
        store.put(window("t"))
        assertFalse("A thread grown past the cap drops its stale copy", small.put(window("t")))
        assertFalse(file.exists())
    }

    @Test fun anotherFormatVersionInsideAValidEnvelopeIsDeleted() = test {
        val store = store()
        val gzipped = java.io.ByteArrayOutputStream().also { out ->
            java.util.zip.GZIPOutputStream(out).use { it.write("""{"version":999,"environmentId":"env","threadId":"t","projection":{}}""".encodeToByteArray()) }
        }.toByteArray()
        val file = store.entryFile("env", "t").apply { parentFile!!.mkdirs() }
        file.writeBytes(cipher.seal(gzipped, "trefoil.thread-cache.v1:env\u0000t".encodeToByteArray()))
        assertNull(store.read("env", "t"))
        assertFalse(file.exists())
    }

    @Test fun evictsLeastRecentlyUsedByCountAcrossEnvironments() = test {
        val store = store(maxEntries = 3)
        store.put(window("a")); store.put(window("b")); store.put(window("c", env = "other"))
        assertNotNull(store.read("env", "a")) // a is now the most recent; b is the eldest
        store.put(window("d"))
        assertNull(store.read("env", "b"))
        assertNotNull(store.read("env", "a")); assertNotNull(store.read("other", "c")); assertNotNull(store.read("env", "d"))
        assertEquals(3, allFiles().size)
    }

    @Test fun evictsLeastRecentlyUsedByStoredBytesAndKeepsTheNewest() = test {
        // Random text compresses little, so entries of one length store about the same bytes.
        fun noise(seed: Int, length: Int = 10_000) = buildString { val r = Random(seed); repeat(length) { append('a' + r.nextInt(26)) } }
        store().put(window("probe", noise(0)))
        val size = allFiles().single().length()
        cleanUp()
        val budget = size * 5 / 2
        val store = store(maxTotalBytes = budget)
        store.put(window("a", noise(1))); store.put(window("b", noise(2)))
        assertEquals(2, allFiles().size)
        store.put(window("c", noise(3)))
        assertNull(store.read("env", "a"))
        assertNotNull(store.read("env", "b")); assertNotNull(store.read("env", "c"))
        assertTrue(allFiles().sumOf { it.length() } <= budget)
        assertFalse("One entry larger than the whole budget is not kept", store.put(window("huge", noise(4, length = 40_000))))
        assertNull(store.read("env", "huge"))
    }

    @Test fun forgettingAnEnvironmentDeletesItsThreadsAndDropsWritesCapturedBefore() = test {
        val store = store()
        store.put(window("t")); store.put(window("t", env = "other"))
        val late = store.ticket("env")
        store.deleteEnvironment("env")
        assertNull(store.read("env", "t"))
        assertFalse(store.write(window("t"), late))
        assertFalse(store.environmentDir("env").exists())
        assertNotNull(store.read("other", "t"))
        store.retainOnly(setOf("env"))
        assertNull(store.read("other", "t"))
        assertTrue(allFiles().isEmpty())
    }

    @Test fun anOlderCaptureNeverOverwritesANewerOne() = test {
        val store = store()
        val older = store.ticket("env"); val newer = store.ticket("env")
        assertTrue(store.write(window("t", "new"), newer))
        assertFalse(store.write(window("t", "old"), older))
        assertEquals(window("t", "new").projection, store.read("env", "t")!!.projection)
    }

    @Test fun aDeletedThreadIsGoneAndItsEarlierCapturesNeverCommit() = test {
        val store = store()
        store.put(window("t")); store.put(window("u"))
        val late = store.ticket("env")
        store.delete("env", "t")
        assertFalse(store.contains("env", "t"))
        assertFalse(store.write(window("t"), late))
        assertNull(store.read("env", "t"))
        assertTrue(store.put(window("t", "recreated")))
        store.retainThreads("env", setOf("u"))
        assertNull(store.read("env", "t")); assertNotNull(store.read("env", "u"))
        assertEquals(1, allFiles().size)
    }

    @Test fun strayTemporaryFilesAreSweptOnFirstUse() = test {
        val first = store()
        first.put(window("t"))
        val entry = first.entryFile("env", "t")
        File(entry.path + ".new").writeBytes(ByteArray(4096))
        File(entry.parentFile, "0".repeat(64) + ".bin.bak").writeBytes(ByteArray(4096))
        val store = store()
        assertNotNull(store.read("env", "t"))
        assertEquals(listOf(entry), allFiles())
    }

    @Test fun recencySurvivesAClockSetBackAcrossARestart() = test {
        val before = store()
        before.put(window("a")); before.put(window("b"))
        // Written before a restart whose clock now reads earlier: the old times stay newer than the clock.
        before.entryFile("env", "a").setLastModified(now.get() + 1_000_000_000)
        val store = store(maxEntries = 2)
        assertNotNull(store.read("env", "b")) // b is now the most recent, past a's time
        store.put(window("c"))
        assertNull(store.read("env", "a"))
        assertNotNull(store.read("env", "b")); assertNotNull(store.read("env", "c"))
    }
}
