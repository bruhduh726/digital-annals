package cz.inknotes.canvas

import org.junit.Assert.assertEquals
import org.junit.Test

class ViewportTest {
    private val eps = 1e-3f

    private fun viewport() = Viewport(pageWidth = 1000f).apply { setViewSize(2000f, 1200f) }

    @Test
    fun firstLayoutFitsWidthAtTop() {
        val v = viewport()
        assertEquals(2f, v.scale, eps)
        assertEquals(0f, v.tx, eps)
        assertEquals(0f, v.ty, eps)
    }

    @Test
    fun docViewRoundTrip() {
        val v = viewport()
        v.zoomBy(1.7f, 300f, 400f)
        v.panBy(-50f, -80f)
        assertEquals(123f, v.toDocX(v.toViewX(123f)), eps)
        assertEquals(456f, v.toDocY(v.toViewY(456f)), eps)
    }

    @Test
    fun zoomKeepsFocusPointFixed() {
        val v = viewport()
        v.panBy(0f, -500f)
        val docX = v.toDocX(700f)
        val docY = v.toDocY(300f)
        v.zoomBy(2f, 700f, 300f)
        assertEquals(700f, v.toViewX(docX), eps)
        assertEquals(300f, v.toViewY(docY), eps)
    }

    @Test
    fun zoomIsClamped() {
        val v = viewport()
        v.zoomBy(1000f, 0f, 0f)
        assertEquals(v.fitScale * Viewport.MAX_ZOOM, v.scale, eps)
        v.zoomBy(0.00001f, 0f, 0f)
        assertEquals(v.fitScale * Viewport.MIN_ZOOM, v.scale, eps)
    }

    @Test
    fun pageCanOverscrollPastItsEdgesWhenZoomedIn() {
        val v = viewport()
        v.zoomBy(2f, 0f, 0f) // page is 4000 px wide in a 2000 px view
        v.panBy(5000f, 0f)
        // Stops with half the view width of background showing beside the page, not flush against it.
        assertEquals(2000f * Viewport.OVERSCROLL_FRACTION, v.tx, eps)
        v.panBy(-99999f, 0f)
        assertEquals(2000f - 4000f - 2000f * Viewport.OVERSCROLL_FRACTION, v.tx, eps)
    }

    @Test
    fun pageFillsTheViewWhenNotZoomedIn() {
        val v = viewport()
        v.panBy(5000f, 0f) // at fit scale, no horizontal overscroll
        assertEquals(0f, v.tx, eps)
    }

    @Test
    fun pageTopStopsAtMiddleOfView() {
        val v = viewport()
        v.panBy(0f, 5000f)
        assertEquals(600f, v.ty, eps)
    }

    @Test
    fun fitWidthKeepsAnchorRow() {
        val v = viewport()
        v.panBy(0f, -3000f)
        v.zoomBy(3f, 1000f, 600f)
        val docY = v.toDocY(600f)
        v.fitWidth(600f)
        assertEquals(2f, v.scale, eps)
        assertEquals(0f, v.tx, eps)
        assertEquals(600f, v.toViewY(docY), eps)
    }

    @Test
    fun rotationKeepsTopRow() {
        val v = viewport()
        v.panBy(0f, -1000f)
        val topDocY = v.toDocY(0f)
        v.setViewSize(1200f, 2000f)
        assertEquals(1.2f, v.scale, eps)
        assertEquals(topDocY, v.toDocY(0f), eps)
    }

    @Test
    fun showRectZoomsAndCentresTheRectangle() {
        val v = viewport()
        v.showRect(200f, 3000f, 250f, 150f) // same aspect as the 2000x1200 view
        assertEquals(8f, v.scale, eps)
        assertEquals(200f, v.toDocX(0f), eps)
        assertEquals(3000f, v.toDocY(0f), eps)
        assertEquals(3150f, v.toDocY(1200f), eps)
    }

    @Test
    fun showRectStaysWithinZoomLimits() {
        val v = viewport()
        v.showRect(0f, 0f, 1f, 1f)
        assertEquals(v.maxScale, v.scale, eps)
    }
}
