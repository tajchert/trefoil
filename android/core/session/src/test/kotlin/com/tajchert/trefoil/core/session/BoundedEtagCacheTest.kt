package com.tajchert.trefoil.core.session

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class BoundedEtagCacheTest {
    @Test fun keepsTheTwoMostRecentWindows() {
        val cache = BoundedEtagCache<String>()
        cache.put("env" to "a", "t-a", "A"); cache.put("env" to "b", "t-b", "B")
        cache.get("env" to "a")
        cache.put("env" to "c", "t-c", "C")
        assertEquals(2, cache.size)
        assertNull("least recently used goes first", cache.get("env" to "b"))
        assertEquals("A", cache.get("env" to "a")!!.value)
    }

    @Test fun forgetEnvironmentDropsOnlyThatEnvironmentAndClearDropsAll() {
        val cache = BoundedEtagCache<String>(maxEntries = 4)
        cache.put("one" to "a", "t", "A"); cache.put("one" to "b", "t", "B"); cache.put("two" to "a", "t", "C")
        cache.forgetEnvironment("one")
        assertEquals(1, cache.size)
        assertEquals("C", cache.get("two" to "a")!!.value)
        cache.clear()
        assertEquals(0, cache.size)
    }

    @Test fun historyBudgetPrefersTheResponseLength() {
        val page = HistoryPage(listOf(JsonObject(mapOf("item" to JsonObject(mapOf("type" to JsonPrimitive("assistant_message")))))), "c", true, emptyList(), 1)
        assertEquals(1_000L, HistoryContinuation.next(page, HistoryContinuation.Budget(), 1_000L)!!.bytes)
        assertEquals(JsonArray(page.items).toString().length.toLong(), HistoryContinuation.next(page, HistoryContinuation.Budget())!!.bytes)
        assertNull(HistoryContinuation.next(page, HistoryContinuation.Budget(), MAX_HISTORY_BYTES))
    }
}
