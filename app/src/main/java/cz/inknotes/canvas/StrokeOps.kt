package cz.inknotes.canvas

import androidx.ink.brush.ExperimentalInkCustomBrushApi
import androidx.ink.strokes.MutableStrokeInputBatch
import androidx.ink.strokes.Stroke
import androidx.ink.strokes.StrokeInput
import kotlin.math.cos
import kotlin.math.sin

/** Creates modified copies of ink strokes (strokes are immutable). */
object StrokeOps {

    fun translate(stroke: Stroke, dx: Float, dy: Float): Stroke =
        remap(stroke) { p, out -> out.x = p.x + dx; out.y = p.y + dy; out.orientation = p.orientationRadians }

    fun recolor(stroke: Stroke, argb: Int): Stroke =
        if (stroke.brush.colorIntArgb == argb) stroke else stroke.copy(stroke.brush.copyWithColorIntArgb(argb))

    /** Sets every selected stroke to the same brush width (a preset thickness, not a geometric resize). */
    fun resize(stroke: Stroke, size: Float): Stroke =
        if (stroke.brush.size == size) stroke
        else stroke.copy(stroke.brush.copy(size = size, epsilon = minOf(stroke.brush.epsilon, size / 4f)))

    /** Scales the stroke's shape (and pen width) by [factor] around ([originX], [originY]). */
    fun scale(stroke: Stroke, factor: Float, originX: Float, originY: Float): Stroke {
        val scaled = remap(stroke) { p, out ->
            out.x = originX + (p.x - originX) * factor
            out.y = originY + (p.y - originY) * factor
            out.orientation = p.orientationRadians
        }
        return scaled.copy(scaled.brush.copy(size = scaled.brush.size * factor, epsilon = scaled.brush.epsilon * factor))
    }

    /** Rotates the stroke's shape by [radians] around ([originX], [originY]). */
    fun rotate(stroke: Stroke, radians: Float, originX: Float, originY: Float): Stroke {
        val c = cos(radians); val s = sin(radians)
        val hasOrientation = stroke.inputs.hasOrientation()
        return remap(stroke) { p, out ->
            val dx = p.x - originX; val dy = p.y - originY
            out.x = originX + dx * c - dy * s
            out.y = originY + dx * s + dy * c
            // A round nib looks the same at any orientation, but keep it correct for other brushes.
            // NO_ORIENTATION is a sentinel, not an angle: leave strokes without orientation data alone.
            out.orientation = if (hasOrientation) normalizeAngle(p.orientationRadians + radians) else p.orientationRadians
        }
    }

    private class Point(var x: Float = 0f, var y: Float = 0f, var orientation: Float = 0f)

    /** Builds a copy of [stroke] with every input point passed through [map]; brush unchanged. */
    private inline fun remap(stroke: Stroke, map: (StrokeInput, Point) -> Unit): Stroke {
        val src = stroke.inputs
        val batch = MutableStrokeInputBatch()
        val p = StrokeInput()
        val out = Point()
        for (i in 0 until src.size) {
            src.populate(i, p)
            map(p, out)
            batch.add(
                StrokeInput.create(
                    x = out.x,
                    y = out.y,
                    elapsedTimeMillis = p.elapsedTimeMillis,
                    toolType = p.toolType,
                    strokeUnitLengthCm = p.strokeUnitLengthCm,
                    pressure = p.pressure,
                    tiltRadians = p.tiltRadians,
                    orientationRadians = out.orientation,
                ),
            )
        }
        // Keeps noise-based brush effects identical after the transform.
        @OptIn(ExperimentalInkCustomBrushApi::class)
        batch.setNoiseSeed(src.getNoiseSeed())
        return Stroke(stroke.brush, batch)
    }

    private fun normalizeAngle(radians: Float): Float {
        val twoPi = (Math.PI * 2).toFloat()
        var a = radians % twoPi
        if (a < 0f) a += twoPi
        return a
    }
}
