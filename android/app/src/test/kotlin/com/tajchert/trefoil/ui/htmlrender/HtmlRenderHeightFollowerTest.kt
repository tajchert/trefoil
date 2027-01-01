package com.tajchert.trefoil.ui.htmlrender

import org.junit.Assert.assertEquals
import org.junit.Test

class HtmlRenderHeightFollowerTest {
    private var time = 0L
    private var pending: Pair<Long, () -> Unit>? = null
    private var shown = 0f
    private val follower = HtmlRenderHeightFollower({ time }) { delayMs, action ->
        pending = time + delayMs to action
        val cancel = { pending = null }
        cancel
    }

    private fun report(height: Float, after: Long = 10, width: Int = 360): Float {
        advance(after)
        follower.report(height, width) { shown = it }
        return shown
    }

    private fun advance(ms: Long) {
        val end = time + ms
        pending?.takeIf { it.first <= end }?.let { (at, action) ->
            time = at
            pending = null
            action()
        }
        time = end
    }

    @Test fun aPageThatKeepsFlippingIsHeldAtItsTallerHeightUntilItsWidthChanges() {
        listOf(300f, 400f, 300f, 400f, 300f).forEach { report(it) }
        assertEquals(400f, report(400f))
        assertEquals(400f, report(300f))
        assertEquals(400f, report(900f, after = 5000))
        // At a new width it is a new layout: followed again, and held only by flips seen there.
        assertEquals(200f, report(200f, width = 500))
        assertEquals(260f, report(260f, width = 500))
    }

    @Test fun aPageChasingItsFrameIsPausedTwiceThenHeld() {
        var height = 300f
        report(height)
        repeat(7) { height += 50; assertEquals(height, report(height)) }
        // The eighth growth within two seconds waits 300 ms.
        assertEquals(height, report(height + 50))
        advance(299)
        assertEquals(height, shown)
        advance(1)
        height += 50
        assertEquals(height, shown)
        // It grows right after the pause, so the next wait is 600 ms.
        assertEquals(height, report(height + 50))
        advance(600)
        height += 50
        assertEquals(height, shown)
        assertEquals(height, report(height + 50))
        advance(5000)
        assertEquals(height, shown)
        assertEquals(height, report(height + 500))
        // A shrink or a new width lets it move again.
        assertEquals(200f, report(200f))
        assertEquals(250f, report(250f))
        assertEquals(900f, report(900f, width = 500))
    }

    @Test fun legitimateGrowthIsFollowed() {
        var height = 300f
        report(height)
        repeat(20) { height += 50; assertEquals(height, report(height, after = 400)) }
        // Past the fit cap nothing changes on screen, so it is not counted.
        repeat(20) { report(30_000f + it) }
        assertEquals(20_000f, shown)
    }

    @Test fun aNewReportReplacesAPendingPause() {
        var height = 300f
        report(height)
        repeat(8) { height += 50; report(height) }
        assertEquals(250f, report(250f))
        advance(1000)
        assertEquals(250f, shown)
    }
}
