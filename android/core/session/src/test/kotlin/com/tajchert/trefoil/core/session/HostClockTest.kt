package com.tajchert.trefoil.core.session

import java.time.Instant
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HostClockTest {
    private fun offset(environmentId: String?) = HostClock.toHost(environmentId, 0L)

    @Test fun offsetIsTheOneNearestZeroWithinTheRequestWindow() {
        HostClock.record("clock-a", 5_000, requestedAt = 1_000, receivedAt = 2_000)
        assertEquals(3_000L, offset("clock-a"))
        HostClock.record("clock-a", 400, requestedAt = 1_000, receivedAt = 2_000)
        assertEquals(-600L, offset("clock-a"))
        HostClock.record("clock-a", 1_500, requestedAt = 1_000, receivedAt = 2_000)
        assertEquals("Agreeing clocks do not take on the latency", 0L, offset("clock-a"))
    }

    @Test fun offsetsArePerEnvironmentAndAMissingTimeRemovesOne() {
        HostClock.record("clock-b", 9_000, requestedAt = 0, receivedAt = 1_000)
        HostClock.record("clock-c", 3_000, requestedAt = 0, receivedAt = 1_000)
        assertEquals(8_000L, offset("clock-b")); assertEquals(2_000L, offset("clock-c"))
        HostClock.record("clock-b", null, requestedAt = 0, receivedAt = 1_000)
        assertEquals(0L, offset("clock-b")); assertEquals(2_000L, offset("clock-c"))
        assertEquals(0L, offset(null)); assertEquals(0L, offset("clock-unknown"))
    }

    @Test fun aLiveUpdateOnlyRaisesAKnownOffset() {
        HostClock.observe("clock-d", 9_000, receivedAt = 1_000)
        assertEquals("No reading yet", 0L, offset("clock-d"))
        HostClock.record("clock-d", 3_000, requestedAt = 0, receivedAt = 1_000)
        HostClock.observe("clock-d", 6_000, receivedAt = 5_000)
        assertEquals("An older stamp proves nothing", 2_000L, offset("clock-d"))
        HostClock.observe("clock-d", 9_000, receivedAt = 5_000)
        assertEquals(4_000L, offset("clock-d"))
    }

    @Test fun serverTimeParsesLeniently() {
        assertEquals(Instant.parse("2026-01-01T10:00:00.250Z").toEpochMilli(), HostClock.parse(JsonPrimitive("2026-01-01T10:00:00.250Z")))
        listOf(null, JsonNull, JsonPrimitive(5), JsonPrimitive("soon")).forEach { assertNull(HostClock.parse(it)) }
    }
}
