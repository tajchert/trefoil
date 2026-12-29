/* Adapted from T3 Code client-runtime clock.ts (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.core.session

import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/**
 * How far each environment's clock runs ahead of this device's, for elapsed timers whose start the host stamped. Timers read
 * it on every tick, so a reconnect's new reading lands by itself. Ages, snoozes and deadlines stay on the device clock.
 */
object HostClock {
    private val offsets = ConcurrentHashMap<String, Long>()

    /**
     * T3 `recordServerClock`: the host stamped [serverTime] between [requestedAt] and [receivedAt], so the offset nearest 0
     * within that window is kept and clocks that agree read as 0. Without a [serverTime] the environment's offset is removed.
     */
    fun record(environmentId: String, serverTime: Long?, requestedAt: Long, receivedAt: Long) {
        if (serverTime == null) { offsets.remove(environmentId); return }
        offsets[environmentId] = when {
            serverTime > receivedAt -> serverTime - receivedAt
            serverTime < requestedAt -> serverTime - requestedAt
            else -> 0L
        }
    }

    /**
     * T3 `observeServerTime`: a live update received at [receivedAt] cannot be stamped later than the host's clock, so a
     * [serverTime] ahead of the kept offset raises it. Never lowers one, and does nothing for an environment without one.
     */
    fun observe(environmentId: String, serverTime: Long, receivedAt: Long) {
        offsets.computeIfPresent(environmentId) { _, offset -> maxOf(offset, serverTime - receivedAt) }
    }

    /** T3 `toServerClock`: [deviceMillis] on the environment's clock; unchanged when its offset is unknown. */
    fun toHost(environmentId: String?, deviceMillis: Long): Long = deviceMillis + (environmentId?.let(offsets::get) ?: 0L)

    internal fun parse(value: JsonElement?): Long? =
        (value as? JsonPrimitive)?.takeIf { it.isString }?.let { runCatching { Instant.parse(it.content).toEpochMilli() }.getOrNull() }
}
