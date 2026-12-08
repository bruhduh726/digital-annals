package cz.inknotes.model

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Geometry of a plot: a frame (document units, y down) with grid lines every [step] through the
 * origin ([ox], [oy]). The frame edges and the origin always lie on grid lines, so enlarging the
 * frame adds whole grid cells and the spacing never changes.
 */
data class AxesLayout(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val ox: Float,
    val oy: Float,
    val step: Float,
) {
    /** x of every vertical grid line, frame edges included, left to right. */
    fun gridXs(): List<Float> = lines(ox, left, right)

    /** y of every horizontal grid line, frame edges included, top to bottom. */
    fun gridYs(): List<Float> = lines(oy, top, bottom)

    private fun lines(origin: Float, from: Float, to: Float): List<Float> {
        val first = ((from - origin) / step).roundToInt()
        val last = ((to - origin) / step).roundToInt()
        return (first..last).map { origin + it * step }
    }

    /** The origin moved to the grid intersection nearest (x, y) inside the frame. */
    fun withOrigin(x: Float, y: Float): AxesLayout =
        copy(ox = snap(ox, x).coerceIn(left, right), oy = snap(oy, y).coerceIn(top, bottom))

    /**
     * The frame spanned by the fixed corner ([anchorX], [anchorY]) and the dragged one at (x, y),
     * snapped to whole cells (at least one, at most [MAX_CELLS] per side). The origin stays put
     * unless the frame no longer contains it.
     */
    fun withFrame(anchorX: Float, anchorY: Float, x: Float, y: Float): AxesLayout {
        val ex = edge(ox, anchorX, x)
        val ey = edge(oy, anchorY, y)
        val l = min(anchorX, ex); val r = max(anchorX, ex)
        val t = min(anchorY, ey); val b = max(anchorY, ey)
        return AxesLayout(l, t, r, b, ox.coerceIn(l, r), oy.coerceIn(t, b), step)
    }

    private fun snap(origin: Float, v: Float) = origin + ((v - origin) / step).roundToInt() * step

    private fun edge(origin: Float, anchor: Float, v: Float): Float {
        var cells = ((v - anchor) / step).roundToInt()
        if (cells == 0) cells = if (v >= anchor) 1 else -1
        cells = cells.coerceIn(-MAX_CELLS, MAX_CELLS)
        // Re-derive from the origin so the edge lies exactly on a grid line.
        val k = ((anchor - origin) / step).roundToInt() + cells
        return origin + k * step
    }

    companion object {
        const val MAX_CELLS = 100

        /**
         * A new plot dragged from (x0, y0) to (x1, y1): the origin at the bottom-left corner, the
         * frame rounded to whole cells of [step].
         */
        fun create(x0: Float, y0: Float, x1: Float, y1: Float, step: Float): AxesLayout {
            val ox = min(x0, x1); val oy = max(y0, y1)
            val cx = (abs(x1 - x0) / step).roundToInt().coerceIn(1, MAX_CELLS)
            val cy = (abs(y1 - y0) / step).roundToInt().coerceIn(1, MAX_CELLS)
            return AxesLayout(ox, oy - cy * step, ox + cx * step, oy, ox, oy, step)
        }
    }
}
