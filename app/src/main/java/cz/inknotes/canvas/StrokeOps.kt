package cz.inknotes.canvas

import androidx.ink.brush.ExperimentalInkCustomBrushApi
import androidx.ink.strokes.MutableStrokeInputBatch
import androidx.ink.strokes.Stroke
import androidx.ink.strokes.StrokeInput

/** Creates modified copies of ink strokes (strokes are immutable). */
object StrokeOps {

    fun translate(stroke: Stroke, dx: Float, dy: Float): Stroke {
        val src = stroke.inputs
        val batch = MutableStrokeInputBatch()
        val p = StrokeInput()
        for (i in 0 until src.size) {
            src.populate(i, p)
            batch.add(
                StrokeInput.create(
                    x = p.x + dx,
                    y = p.y + dy,
                    elapsedTimeMillis = p.elapsedTimeMillis,
                    toolType = p.toolType,
                    strokeUnitLengthCm = p.strokeUnitLengthCm,
                    pressure = p.pressure,
                    tiltRadians = p.tiltRadians,
                    orientationRadians = p.orientationRadians,
                ),
            )
        }
        // Keeps noise-based brush effects identical after the move.
        @OptIn(ExperimentalInkCustomBrushApi::class)
        batch.setNoiseSeed(src.getNoiseSeed())
        return Stroke(stroke.brush, batch)
    }

    fun recolor(stroke: Stroke, argb: Int): Stroke =
        if (stroke.brush.colorIntArgb == argb) stroke else stroke.copy(stroke.brush.copyWithColorIntArgb(argb))

    fun resize(stroke: Stroke, size: Float): Stroke =
        if (stroke.brush.size == size) stroke
        else stroke.copy(stroke.brush.copy(size = size, epsilon = minOf(stroke.brush.epsilon, size / 4f)))
}
