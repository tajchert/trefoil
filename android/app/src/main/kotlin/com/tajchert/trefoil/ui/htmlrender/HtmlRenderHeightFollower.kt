/*
 * Adapted from T3 Code (MIT), packages/shared/src/htmlRender.ts (htmlRenderHeightFollower).
 * Copyright (c) 2026 T3 Tools Inc. Licensed under the MIT License.
 */
package com.tajchert.trefoil.ui.htmlrender

import com.tajchert.trefoil.core.model.HTML_RENDER_MAX_FIT_HEIGHT
import com.tajchert.trefoil.core.model.HTML_RENDER_MIN_HEIGHT
import kotlin.math.ceil
import kotlin.math.sign

private const val GROWTH_PAUSE_MS = 300L

/**
 * Holds the frame of a page that chases its height: for good once it keeps changing direction, or until it
 * shrinks or changes width once it keeps growing. A chasing page is quiet while the frame pauses and grows
 * right after; the second pause is longer, so steady growth cannot match both.
 *
 * [schedule] runs its action after the delay and returns how to cancel it.
 */
internal class HtmlRenderHeightFollower(
    private val now: () -> Long,
    private val schedule: (delayMs: Long, action: () -> Unit) -> (() -> Unit),
) {
    private var previous: Float? = null
    private var previousWidth: Int? = null
    private var direction = 0f
    private var flips = emptyList<Long>()
    private var flipHeld = false
    private var grows = emptyList<Long>()
    private var chases = 0
    private var resumedAt: Long? = null
    private var cancelPause: (() -> Unit)? = null

    fun report(reported: Float, width: Int, apply: (Float) -> Unit) {
        val time = now()
        val paused = cancelPause != null
        cancelPause?.invoke()
        cancelPause = null
        if (flipHeld) return apply(previous!!)
        // Changes count as the frame shows them, so a page past the fit cap is never held.
        val height = ceil(reported).coerceIn(HTML_RENDER_MIN_HEIGHT.toFloat(), HTML_RENDER_MAX_FIT_HEIGHT.toFloat())
        val shown = previous ?: height
        val next = sign(height - shown)
        val resized = width != previousWidth
        previousWidth = width
        if (next != 0f && next == -direction) {
            flips = flips.filter { time - it < 1000 } + time
            flipHeld = flips.size >= 4
        }
        if (next != 0f) direction = next
        if (flipHeld) return maxOf(height, shown).let { previous = it; apply(it) }
        if (resized || next < 0 || paused) {
            grows = emptyList()
            chases = 0
        } else if (next > 0) {
            if (chases == 2) return apply(shown)
            grows = grows.filter { time - it < 2000 } + time
            chases = if (resumedAt?.let { time - it <= GROWTH_PAUSE_MS } == true) chases + 1 else 0
            if (chases > 0 || grows.size >= 8) {
                if (chases < 2) {
                    cancelPause = schedule(GROWTH_PAUSE_MS * (chases + 1)) {
                        cancelPause = null
                        grows = emptyList()
                        resumedAt = now()
                        previous = height
                        apply(height)
                    }
                }
                return apply(shown)
            }
        }
        previous = height
        apply(height)
    }
}
