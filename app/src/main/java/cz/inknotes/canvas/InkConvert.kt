package cz.inknotes.canvas

import androidx.ink.brush.Brush
import androidx.ink.brush.InputToolType
import androidx.ink.brush.StockBrushes
import androidx.ink.geometry.MutableVec
import androidx.ink.strokes.MutableStrokeInputBatch
import androidx.ink.strokes.Stroke
import androidx.ink.strokes.StrokeInput
import cz.inknotes.model.InkBrush
import cz.inknotes.model.InkStroke
import kotlin.math.roundToInt

/** Converts between Jetpack Ink strokes and the file-format [InkStroke], and extracts outlines. */
object InkConvert {

    private val pressurePen by lazy { StockBrushes.pressurePen() }

    fun toModel(stroke: Stroke): InkStroke {
        val inputs = stroke.inputs
        val n = inputs.size
        val p = StrokeInput()
        val xs = ArrayList<Float>(n); val ys = ArrayList<Float>(n); val ts = ArrayList<Long>(n)
        val ps = if (inputs.hasPressure()) ArrayList<Float>(n) else null
        val tilts = if (inputs.hasTilt()) ArrayList<Float>(n) else null
        val orients = if (inputs.hasOrientation()) ArrayList<Float>(n) else null
        for (i in 0 until n) {
            inputs.populate(i, p)
            xs += round(p.x, 100f); ys += round(p.y, 100f); ts += p.elapsedTimeMillis
            ps?.add(round(p.pressure, 1000f))
            tilts?.add(round(p.tiltRadians, 1000f))
            orients?.add(round(p.orientationRadians, 1000f))
        }
        val b = stroke.brush
        return InkStroke(
            brush = InkBrush(InkBrush.PRESSURE_PEN, InkBrush.colorString(b.colorIntArgb), b.size, b.epsilon),
            x = xs, y = ys, t = ts, p = ps, tilt = tilts, orient = orients,
        )
    }

    fun fromModel(model: InkStroke): Stroke {
        val brush = Brush.createWithColorIntArgb(familyOf(model.brush.family), model.brush.argb, model.brush.size, model.brush.epsilon)
        val batch = MutableStrokeInputBatch()
        for (i in 0 until model.size) {
            batch.add(
                StrokeInput.create(
                    x = model.x[i],
                    y = model.y[i],
                    elapsedTimeMillis = model.t[i],
                    toolType = InputToolType.STYLUS,
                    pressure = model.p?.get(i) ?: StrokeInput.NO_PRESSURE,
                    tiltRadians = model.tilt?.get(i) ?: StrokeInput.NO_TILT,
                    orientationRadians = model.orient?.get(i) ?: StrokeInput.NO_ORIENTATION,
                ),
            )
        }
        return Stroke(brush, batch)
    }

    /** Unknown families (from a newer app version) fall back to the pressure pen. */
    private fun familyOf(id: String) = when (id) {
        InkBrush.PRESSURE_PEN -> pressurePen
        else -> pressurePen
    }

    /** Closed outline polygons of the stroke's mesh, as interleaved x,y document coordinates. */
    fun outlines(stroke: Stroke): List<FloatArray> {
        val mesh = stroke.shape
        val v = MutableVec()
        val result = ArrayList<FloatArray>()
        for (group in 0 until mesh.getRenderGroupCount()) {
            for (outline in 0 until mesh.getOutlineCount(group)) {
                val count = mesh.getOutlineVertexCount(group, outline)
                if (count < 3) continue
                val poly = FloatArray(count * 2)
                for (i in 0 until count) {
                    mesh.populateOutlinePosition(group, outline, i, v)
                    poly[2 * i] = v.x
                    poly[2 * i + 1] = v.y
                }
                result += poly
            }
        }
        return result
    }

    private fun round(v: Float, scale: Float) = (v * scale).roundToInt() / scale
}
