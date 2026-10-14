package cz.inknotes.model

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Angle of a straight line in document coordinates (y grows downward), reported the
 * mathematical way: counterclockwise from the horizontal, in [0, 180) degrees, direction ignored.
 * Lines within [SNAP_DEGREES] of a multiple of 45° snap onto it.
 */
object LineAngle {

    /** [endX]/[endY] is the (possibly snapped) end point to draw. */
    data class Result(val degrees: Float, val endX: Float, val endY: Float, val snapped: Boolean)

    const val SNAP_DEGREES = 1.5f
    private const val SNAP_STEP = 45f

    fun measure(x0: Float, y0: Float, x1: Float, y1: Float): Result {
        val dx = x1 - x0
        val dy = y1 - y0
        val length = hypot(dx, dy)
        if (length == 0f) return Result(0f, x1, y1, false)
        // Direction angle in (-180, 180], counterclockwise, from screen coordinates.
        val direction = Math.toDegrees(atan2(-dy.toDouble(), dx.toDouble())).toFloat()
        val nearest = (direction / SNAP_STEP).roundToInt() * SNAP_STEP
        val snapped = abs(direction - nearest) <= SNAP_DEGREES
        val drawDirection = if (snapped) nearest else direction
        val (ex, ey) = if (snapped) {
            val rad = Math.toRadians(drawDirection.toDouble())
            Pair(x0 + (length * cos(rad)).toFloat(), y0 - (length * sin(rad)).toFloat())
        } else Pair(x1, y1)
        return Result(normalize(drawDirection), ex, ey, snapped)
    }

    /** Maps a direction to the undirected line angle in [0, 180). */
    fun normalize(direction: Float): Float {
        var a = direction % 180f
        if (a < 0f) a += 180f
        if (a >= 179.95f) a = 0f
        return a
    }

    fun format(degrees: Float): String = "${normalize(degrees.roundToInt().toFloat()).roundToInt()}°"
}
