package com.tajchert.trefoil.ui.pr

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay

internal const val MINUTE_CLOCK_PERIOD_MILLIS = 60_000L

/** Reads the clock now and then once a minute, until cancelled. */
internal suspend fun tickMinutes(clock: () -> Long, onTick: (Long) -> Unit): Nothing {
    while (true) {
        onTick(clock())
        delay(MINUTE_CLOCK_PERIOD_MILLIS)
    }
}

/**
 * [clock] read about once a minute while the screen is started, so "5 min ago" labels keep counting on an idle screen
 * (and catch up at once on return). A change of [key] reads it again. A pinned clock simply never moves.
 */
@Composable
internal fun rememberMinuteClock(key: Any? = null, clock: () -> Long): Long {
    val read by rememberUpdatedState(clock)
    var now by remember(key) { mutableLongStateOf(clock()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, key) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { tickMinutes({ read() }) { now = it } }
    }
    return now
}
