package com.tajchert.trefoil.security

import android.content.Context
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecentSearchStoreTest {
    private val context = RuntimeEnvironment.getApplication()
    private val file = File(context.noBackupFilesDir, "recent-searches.v1")

    /** Robolectric has no Android Keystore: a reversible stand-in that keeps the text out of the file. */
    private val cipher = object : SearchCipher {
        override fun seal(plain: ByteArray) = plain.map { (it.toInt() xor 0x5a).toByte() }.toByteArray()
        override fun open(sealed: ByteArray) = seal(sealed)
    }

    private fun store() = RecentSearchStore(context, cipher, Dispatchers.Unconfined)

    @Before fun clean() { file.delete() }

    @Test fun searchesSurviveARestartSealedAndPerMachine() = runBlocking {
        val first = store()
        first.remember("env", "private query").join()
        first.remember("other", "two").join()
        assertFalse(file.readBytes().decodeToString().contains("private query"))
        // A search added before anything was loaded keeps the stored ones.
        val second = store()
        second.remember("env", "next").join()
        assertEquals(listOf("next", "private query"), second.searches.value["env"])
        second.clear("env").join()
        val third = store().also { it.load().join() }
        assertNull(third.searches.value["env"])
        assertEquals(listOf("two"), third.searches.value["other"])
        third.clear("other").join()
        assertFalse(file.exists())
    }

    @Test fun anUnreadableFileStartsOver() = runBlocking {
        file.writeBytes(byteArrayOf(1, 2, 3))
        val store = store()
        store.load().join()
        assertTrue(store.searches.value.isEmpty())
        store.remember("env", "one").join()
        assertEquals(listOf("one"), store().also { it.load().join() }.searches.value["env"])
    }

    @Test fun thePlaintextPreferencesAreRemoved() = runBlocking {
        val old = context.getSharedPreferences("trefoil.search", Context.MODE_PRIVATE)
        old.edit().putString("env", """["private query"]""").commit()
        store().load().join()
        assertNull(context.getSharedPreferences("trefoil.search", Context.MODE_PRIVATE).getString("env", null))
    }
}
