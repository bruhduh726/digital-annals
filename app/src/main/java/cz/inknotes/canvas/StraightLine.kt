package cz.inknotes.canvas

import androidx.ink.brush.Brush
import androidx.ink.brush.InputToolType
import androidx.ink.strokes.MutableStrokeInputBatch
import androidx.ink.strokes.Stroke
import androidx.ink.strokes.StrokeInput
import kotlin.math.hypot

/** Builds a straight stroke between two document points with constant pressure. */
object StraightLine {
    fun build(brush: Brush, x0: Float, y0: Float, x1: Float, y1: Float, pressure: Float): Stroke {
        val length = hypot(x1 - x0, y1 - y0)
        // A few inputs per brush width are plenty for a straight segment and keep previews cheap.
        val n = (length / (brush.size * 3f)).toInt().coerceIn(1, MAX_SEGMENTS) + 1
        val batch = MutableStrokeInputBatch()
        val p = pressure.coerceIn(0.05f, 1f)
        for (i in 0 until n) {
            val t = i / (n - 1f)
            batch.add(
                StrokeInput.create(
                    x = x0 + (x1 - x0) * t,
                    y = y0 + (y1 - y0) * t,
                    elapsedTimeMillis = i * MS_PER_POINT,
                    toolType = InputToolType.STYLUS,
                    pressure = p,
                ),
            )
        }
        return Stroke(brush, batch)
    }

    private const val MAX_SEGMENTS = 64
    private const val MS_PER_POINT = 8L
}
