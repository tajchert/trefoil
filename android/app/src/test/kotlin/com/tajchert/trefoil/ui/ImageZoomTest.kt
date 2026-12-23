package com.tajchert.trefoil.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import org.junit.Assert.assertEquals
import org.junit.Test

class ImageZoomTest {
    /** A 200×100 picture in a 400×800 view fits to 400×200, letterboxed above and below. */
    private val view = Size(400f, 800f)
    private val wide = Size(200f, 100f)

    @Test fun doubleTapZoomsOnTheTappedPoint() {
        val tall = Size(100f, 200f) // fits to 400×800, filling the view
        assertEquals(ImageZoom(2.5f, Offset(150f, -300f)), ImageZoom().doubleTap(Offset(100f, 600f), view, tall))
    }

    @Test fun doubleTapPansOnlyAsFarAsThePictureOverflows() {
        // Zoomed it is 1000×500: 300 px of horizontal pan each way, none vertically inside the 800 px view.
        assertEquals(ImageZoom(2.5f, Offset(300f, 0f)), ImageZoom().doubleTap(Offset(0f, 0f), view, wide))
        assertEquals(ImageZoom(2.5f, Offset(-300f, 0f)), ImageZoom().doubleTap(Offset(400f, 800f), view, wide))
    }

    @Test fun doubleTapOnAZoomedPictureResets() {
        assertEquals(ImageZoom(), ImageZoom(1.2f, Offset(20f, 0f)).doubleTap(Offset(10f, 10f), view, wide))
    }

    @Test fun panAndPinchStayWithinThePictureAndTheZoomRange() {
        assertEquals(ImageZoom(2f, Offset(200f, 0f)), ImageZoom(2f).transform(Offset(900f, 900f), 1f, view, wide))
        assertEquals(ImageZoom(6f, Offset(-10f, 20f)), ImageZoom(2f).transform(Offset(-10f, 20f), 10f, view, wide))
        assertEquals(ImageZoom(), ImageZoom(3f, Offset(300f, 0f)).transform(Offset(5f, 5f), 0.1f, view, wide))
    }

    @Test fun zoomingOutPullsThePanBackIn() {
        assertEquals(ImageZoom(2f, Offset(200f, 0f)), ImageZoom(4f, Offset(600f, 0f)).transform(Offset.Zero, 0.5f, view, wide))
    }
}
