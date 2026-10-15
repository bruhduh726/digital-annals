package cz.inknotes.canvas

import kotlin.math.max
import kotlin.math.min

/**
 * Pan/zoom state mapping document coordinates to view pixels:
 * `view = doc * scale + translation`. Pure Kotlin so it can be unit-tested.
 *
 * The page is [pageWidth] document units wide and extends downward without limit.
 */
class Viewport(val pageWidth: Float) {
    var scale = 1f
        private set
    var tx = 0f
        private set
    var ty = 0f
        private set

    /** Height of the content (e.g. stacked PDF pages); scrolling stops with its end mid-view. */
    var contentHeight = Float.POSITIVE_INFINITY
        set(value) {
            field = value
            clamp()
        }

    private var viewWidth = 0f
    private var viewHeight = 0f

    /** Scale at which the page width exactly fills the view width. */
    val fitScale: Float get() = if (viewWidth > 0f) viewWidth / pageWidth else 1f
    val minScale: Float get() = fitScale * MIN_ZOOM
    val maxScale: Float get() = fitScale * MAX_ZOOM

    fun toViewX(docX: Float) = docX * scale + tx
    fun toViewY(docY: Float) = docY * scale + ty
    fun toDocX(viewX: Float) = (viewX - tx) / scale
    fun toDocY(viewY: Float) = (viewY - ty) / scale

    /**
     * Updates the view size. On first layout the page width is fitted with the top of the page
     * at the top of the view. Later the document point at the top of the view stays in place
     * and the page is re-fitted (e.g. on rotation).
     */
    fun setViewSize(width: Float, height: Float) {
        val first = viewWidth == 0f
        val topDocY = if (first) 0f else toDocY(0f)
        viewWidth = width
        viewHeight = height
        scale = fitScale
        tx = 0f
        ty = -topDocY * scale
        clamp()
    }

    fun panBy(dx: Float, dy: Float) {
        tx += dx
        ty += dy
        clamp()
    }

    /** Zooms by [factor] keeping the view point ([focusX], [focusY]) fixed. */
    fun zoomBy(factor: Float, focusX: Float, focusY: Float) {
        val newScale = (scale * factor).coerceIn(minScale, maxScale)
        val k = newScale / scale
        tx = focusX - (focusX - tx) * k
        ty = focusY - (focusY - ty) * k
        scale = newScale
        clamp()
    }

    /** Fits the page width to the view, keeping the document row under [anchorViewY] in place. */
    fun fitWidth(anchorViewY: Float) {
        val docY = toDocY(anchorViewY)
        scale = fitScale
        tx = 0f
        ty = anchorViewY - docY * scale
        clamp()
    }

    /**
     * Shows the document rectangle ([x], [y], [width], [height]) as large as fits, centred
     * (within the zoom and scroll limits). Used when the PC live viewer moves the tablet's view.
     */
    fun showRect(x: Float, y: Float, width: Float, height: Float) {
        if (viewWidth <= 0f || width <= 0f || height <= 0f) return
        scale = min(viewWidth / width, viewHeight / height).coerceIn(minScale, maxScale)
        tx = viewWidth / 2f - (x + width / 2f) * scale
        ty = viewHeight / 2f - (y + height / 2f) * scale
        clamp()
    }

    /** Copies the transform into a 9-value affine matrix (android.graphics.Matrix order). */
    fun docToViewValues(out: FloatArray) {
        out[0] = scale; out[1] = 0f; out[2] = tx
        out[3] = 0f; out[4] = scale; out[5] = ty
        out[6] = 0f; out[7] = 0f; out[8] = 1f
    }

    private fun clamp() {
        if (viewWidth <= 0f) return
        val contentWidth = pageWidth * scale
        tx = if (contentWidth <= viewWidth) tx.coerceIn(0f, viewWidth - contentWidth)
        else {
            // Zoomed in past fit width: let the page edge stop short of the view edge (as the top
            // of the page already can, below), so the background beside the page stays reachable.
            val marginX = viewWidth * OVERSCROLL_FRACTION
            tx.coerceIn(viewWidth - contentWidth - marginX, marginX)
        }
        // The top edge of the page may not move below the middle of the view.
        ty = ty.coerceAtMost(max(0f, viewHeight * 0.5f))
        if (contentHeight.isFinite()) ty = ty.coerceAtLeast(min(0f, viewHeight * 0.5f - contentHeight * scale))
    }

    companion object {
        const val MIN_ZOOM = 0.25f
        const val MAX_ZOOM = 10f
        /** How far past the left/right page edge panning can go, as a fraction of the view width. */
        const val OVERSCROLL_FRACTION = 0.5f
    }
}
