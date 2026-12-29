package com.tajchert.trefoil.ui.pr

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MinuteClockTest {
    @Test fun readsAtOnceAndThenOnceAMinute() = runTest {
        val ticks = mutableListOf<Long>()
        val job = launch { tickMinutes({ currentTime }) { ticks += it } }
        runCurrent()
        advanceTimeBy(2 * MINUTE_CLOCK_PERIOD_MILLIS + 1)
        job.cancel()
        assertEquals(listOf(0L, 60_000L, 120_000L), ticks)
    }
}
