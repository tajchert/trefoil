package com.tajchert.trefoil.ui

import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.tajchert.trefoil.core.model.ConnectionStatus
import com.tajchert.trefoil.core.model.ThreadSummary
import com.tajchert.trefoil.core.session.HostClock
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.coroutines.coroutineContext

/** A frozen wall clock for previews and screenshot tests; null (the default) reads real time. */
internal val LocalFixedClock = staticCompositionLocalOf<Long?> { null }

/** The environment whose host stamped the start times shown below here; its clock drives their elapsed timers. */
internal val LocalClockEnvironment = compositionLocalOf<String?> { null }

/**
 * The clock for one thread row: the host's while the row shows how long a turn has worked or waited, the device's [now] otherwise
 * (an age is not a running timer). [fixed] marks a frozen screenshot clock.
 */
internal fun threadRowClock(thread: ThreadSummary, connection: ConnectionStatus, environmentId: String?, now: Long, fixed: Boolean): Long =
    if (!fixed && when (threadIndicator(thread, connection).kind) {
            "working" -> threadWorkStartedAt(thread)
            "waiting" -> thread.latestRunCompletedAt
            else -> null
        } != null) HostClock.toHost(environmentId, now) else now

/** Reads the clock of [environmentId]'s host. Detail routes stop clock work while backgrounded; returning immediately reads wall time. */
@Composable
internal fun rememberThreadWorkClock(ticking: Boolean, environmentId: String? = LocalClockEnvironment.current): Long {
    LocalFixedClock.current?.let { return it }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val clock by produceState(System.currentTimeMillis(), lifecycle, ticking) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            do {
                value = System.currentTimeMillis()
                if (!ticking) awaitCancellation()
                delay(nextThreadClockDelay(value, true, emptyList()))
            } while (coroutineContext.isActive)
        }
    }
    return HostClock.toHost(environmentId, clock)
}
