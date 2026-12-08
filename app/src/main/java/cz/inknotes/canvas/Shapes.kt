package cz.inknotes.canvas

import androidx.ink.brush.Brush
import androidx.ink.brush.InputToolType
import androidx.ink.strokes.MutableStrokeInputBatch
import androidx.ink.strokes.Stroke
import androidx.ink.strokes.StrokeInput
import cz.inknotes.model.AxesLayout
import cz.inknotes.model.LineAngle
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sin

/**
 * Shapes drawn with the shape tool: ordinary ink strokes (so saving, undo and other PDF readers
 * need nothing new), recognisable later by their input timestamps, which advance by a fixed
 * step per shape kind ([Kind.dt]) — a hand-drawn stroke never does that. Their geometry is read
 * back from the points, so a selected shape can be reshaped ([recognize]).
 *
 * A plot ([Kind.AXIS_X], [Kind.AXIS_Y], [Kind.GRID]) is several strokes: two arrows and one
 * stroke per grid line, laid out by [AxesLayout].
 */
object Shapes {

    enum class Kind(val dt: Long) { RECT(11), CIRCLE(13), AXIS_X(17), GRID(19), AXIS_Y(23) }

    /** What the shape tool draws. */
    enum class Tool { RECT, CIRCLE, AXES }

    /** Grid lines of a plot: light and thin, so they guide without dominating the drawing. */
    const val GRID_COLOR = 0xFFB4BCC8.toInt()

    fun kindOf(stroke: Stroke): Kind? {
        val inputs = stroke.inputs
        if (inputs.size < 2) return null
        val p = StrokeInput()
        inputs.populate(0, p)
        if (p.elapsedTimeMillis != 0L) return null
        inputs.populate(1, p)
        val kind = Kind.entries.firstOrNull { it.dt == p.elapsedTimeMillis } ?: return null
        for (i in 2 until inputs.size) {
            inputs.populate(i, p)
            if (p.elapsedTimeMillis != i * kind.dt) return null
        }
        return kind
    }

    // ------------------------------------------------------------ building

    fun rect(brush: Brush, l: Float, t: Float, r: Float, b: Float, pressure: Float): Stroke =
        polyline(brush, Kind.RECT, floatArrayOf(l, t, r, t, r, b, l, b, l, t), pressure)

    fun circle(brush: Brush, cx: Float, cy: Float, radius: Float, pressure: Float): Stroke {
        val n = (2 * Math.PI * radius / (brush.size * 1.5f)).toInt().coerceIn(32, 360)
        val pts = FloatArray(2 * (n + 1))
        for (i in 0..n) {
            val a = 2 * Math.PI * i / n - Math.PI / 2
            pts[2 * i] = cx + radius * cos(a).toFloat()
            pts[2 * i + 1] = cy + radius * sin(a).toFloat()
        }
        return build(brush, Kind.CIRCLE, pts, pressure)
    }

    /**
     * A plot: grid lines in [gridBrush] and two arrows in [brush] through the origin; the
     * arrows overshoot the frame by [arrowLen] so their tips stay clear of the grid.
     */
    fun axes(brush: Brush, gridBrush: Brush, a: AxesLayout, arrowLen: Float, pressure: Float): List<Stroke> {
        val out = ArrayList<Stroke>()
        for (x in a.gridXs()) if (abs(x - a.ox) > a.step * 1e-3f) {
            out += polyline(gridBrush, Kind.GRID, floatArrayOf(x, a.top, x, a.bottom), GRID_PRESSURE)
        }
        for (y in a.gridYs()) if (abs(y - a.oy) > a.step * 1e-3f) {
            out += polyline(gridBrush, Kind.GRID, floatArrayOf(a.left, y, a.right, y), GRID_PRESSURE)
        }
        val tipX = a.right + arrowLen; val tipY = a.top - arrowLen
        val barb = arrowLen * 0.7f; val half = arrowLen * 0.4f
        out += polyline(
            brush, Kind.AXIS_X,
            floatArrayOf(a.left, a.oy, tipX, a.oy, tipX - barb, a.oy - half, tipX, a.oy, tipX - barb, a.oy + half),
            pressure,
        )
        out += polyline(
            brush, Kind.AXIS_Y,
            floatArrayOf(a.ox, a.bottom, a.ox, tipY, a.ox - half, tipY + barb, a.ox, tipY, a.ox + half, tipY + barb),
            pressure,
        )
        return out
    }

    /** Straight segments through the corner points [xy], with inputs spaced along each segment. */
    private fun polyline(brush: Brush, kind: Kind, xy: FloatArray, pressure: Float): Stroke {
        val pts = ArrayList<Float>()
        pts += xy[0]; pts += xy[1]
        for (k in 1 until xy.size / 2) {
            val x0 = xy[2 * k - 2]; val y0 = xy[2 * k - 1]; val x1 = xy[2 * k]; val y1 = xy[2 * k + 1]
            val n = (hypot(x1 - x0, y1 - y0) / (brush.size * 3f)).toInt().coerceIn(1, 64)
            for (i in 1..n) {
                val t = i / n.toFloat()
                pts += x0 + (x1 - x0) * t; pts += y0 + (y1 - y0) * t
            }
        }
        return build(brush, kind, pts.toFloatArray(), pressure)
    }

    private fun build(brush: Brush, kind: Kind, xy: FloatArray, pressure: Float): Stroke {
        val batch = MutableStrokeInputBatch()
        val p = pressure.coerceIn(0.05f, 1f)
        for (i in 0 until xy.size / 2) {
            batch.add(
                StrokeInput.create(
                    x = xy[2 * i], y = xy[2 * i + 1], elapsedTimeMillis = i * kind.dt,
                    toolType = InputToolType.STYLUS, pressure = p,
                ),
            )
        }
        return Stroke(brush, batch)
    }

    // ------------------------------------------------------------ editing

    /**
     * A selection that can be reshaped by its [handles] (document x, y pairs). [reshape] gives
     * the strokes that replace [source] with handle [index] dragged to (x, y).
     */
    sealed class Edit(val source: List<Stroke>) {
        abstract val handles: FloatArray
        abstract fun reshape(index: Int, x: Float, y: Float): List<Stroke>
        val handleCount get() = handles.size / 2
    }

    class RectEdit(stroke: Stroke, val l: Float, val t: Float, val r: Float, val b: Float, private val pressure: Float) : Edit(listOf(stroke)) {
        override val handles = floatArrayOf(l, t, r, t, r, b, l, b)
        override fun reshape(index: Int, x: Float, y: Float): List<Stroke> {
            val o = (index + 2) % 4
            val ax = handles[2 * o]; val ay = handles[2 * o + 1]
            val (x1, y1) = awayFrom(ax, ay, x, y, source[0].brush.size * 2)
            return listOf(rect(source[0].brush, min(ax, x1), min(ay, y1), max(ax, x1), max(ay, y1), pressure))
        }
    }

    class CircleEdit(stroke: Stroke, val cx: Float, val cy: Float, val radius: Float, private val pressure: Float) : Edit(listOf(stroke)) {
        override val handles = floatArrayOf(cx - radius, cy - radius, cx + radius, cy - radius, cx + radius, cy + radius, cx - radius, cy + radius)
        override fun reshape(index: Int, x: Float, y: Float): List<Stroke> {
            val o = (index + 2) % 4
            val ax = handles[2 * o]; val ay = handles[2 * o + 1]
            // Stays a circle: the larger of the two drag distances sets the diameter.
            val d = max(max(abs(x - ax), abs(y - ay)), source[0].brush.size * 2)
            val sx = if (x - ax == 0f) (handles[2 * index] - ax).sign else (x - ax).sign
            val sy = if (y - ay == 0f) (handles[2 * index + 1] - ay).sign else (y - ay).sign
            return listOf(circle(source[0].brush, ax + sx * d / 2, ay + sy * d / 2, d / 2, pressure))
        }
    }

    /** A straight stroke; its end points are the handles, and the angle snaps as when drawing. */
    class LineEdit(stroke: Stroke, val x0: Float, val y0: Float, val x1: Float, val y1: Float, private val pressure: Float) : Edit(listOf(stroke)) {
        override val handles = floatArrayOf(x0, y0, x1, y1)
        var angle = LineAngle.Result(0f, x1, y1, false); private set
        override fun reshape(index: Int, x: Float, y: Float): List<Stroke> {
            val fx = handles[2 * (1 - index)]; val fy = handles[3 - 2 * index]
            angle = LineAngle.measure(fx, fy, x, y)
            val ex = angle.endX; val ey = angle.endY
            val brush = source[0].brush
            return listOf(if (index == 1) StraightLine.build(brush, fx, fy, ex, ey, pressure) else StraightLine.build(brush, ex, ey, fx, fy, pressure))
        }
    }

    /** A plot: handles are the frame corners, then the origin (snapped to grid intersections). */
    class AxesEdit(source: List<Stroke>, val layout: AxesLayout, private val brush: Brush, private val gridBrush: Brush, private val arrowLen: Float, private val pressure: Float) : Edit(source) {
        override val handles = floatArrayOf(layout.left, layout.top, layout.right, layout.top, layout.right, layout.bottom, layout.left, layout.bottom, layout.ox, layout.oy)
        override fun reshape(index: Int, x: Float, y: Float): List<Stroke> {
            val a = if (index == 4) layout.withOrigin(x, y) else {
                val o = (index + 2) % 4
                layout.withFrame(handles[2 * o], handles[2 * o + 1], x, y)
            }
            return axes(brush, gridBrush, a, arrowLen, pressure)
        }
    }

    /** The edit for [selection] (z-order), or null if it is not one whole shape or one straight line. */
    fun recognize(selection: List<Stroke>): Edit? {
        if (selection.isEmpty() || selection.size > MAX_PLOT_STROKES) return null
        if (selection.size == 1) {
            val s = selection[0]
            return when (kindOf(s)) {
                Kind.RECT -> rectOf(s)
                Kind.CIRCLE -> circleOf(s)
                null -> lineOf(s)
                else -> null
            }
        }
        return axesOf(selection)
    }

    private class Points(stroke: Stroke) {
        val n = stroke.inputs.size
        val x = FloatArray(n); val y = FloatArray(n)
        var pressure = 0.5f
        init {
            val p = StrokeInput()
            var sum = 0f; var count = 0
            for (i in 0 until n) {
                stroke.inputs.populate(i, p)
                x[i] = p.x; y[i] = p.y
                if (p.pressure > 0f) { sum += p.pressure; count++ }
            }
            if (count > 0) pressure = sum / count
        }
        fun minX() = x.min(); fun maxX() = x.max(); fun minY() = y.min(); fun maxY() = y.max()
    }

    private fun rectOf(s: Stroke): Edit? {
        val p = Points(s)
        return RectEdit(s, p.minX(), p.minY(), p.maxX(), p.maxY(), p.pressure)
    }

    private fun circleOf(s: Stroke): Edit? {
        val p = Points(s)
        val r = (p.maxX() - p.minX() + p.maxY() - p.minY()) / 4
        return CircleEdit(s, (p.minX() + p.maxX()) / 2, (p.minY() + p.maxY()) / 2, r, p.pressure)
    }

    private fun lineOf(s: Stroke): Edit? {
        val p = Points(s)
        if (p.n < 2) return null
        val x0 = p.x[0]; val y0 = p.y[0]; val x1 = p.x[p.n - 1]; val y1 = p.y[p.n - 1]
        val len = hypot(x1 - x0, y1 - y0)
        if (len < s.brush.size * 4) return null
        // Every point close to the chord, and the stroke does not double back.
        val tol = len * LINE_TOLERANCE + s.brush.size * 0.25f
        val ux = (x1 - x0) / len; val uy = (y1 - y0) / len
        for (i in 0 until p.n) {
            val dx = p.x[i] - x0; val dy = p.y[i] - y0
            if (abs(dx * uy - dy * ux) > tol) return null
            val along = dx * ux + dy * uy
            if (along < -tol || along > len + tol) return null
        }
        return LineEdit(s, x0, y0, x1, y1, p.pressure)
    }

    private fun axesOf(selection: List<Stroke>): Edit? {
        var ax: Stroke? = null; var ay: Stroke? = null
        val grid = ArrayList<Stroke>()
        for (s in selection) when (kindOf(s)) {
            Kind.AXIS_X -> if (ax == null) ax = s else return null
            Kind.AXIS_Y -> if (ay == null) ay = s else return null
            Kind.GRID -> grid += s
            else -> return null
        }
        if (ax == null || ay == null || grid.isEmpty()) return null
        val px = Points(ax); val py = Points(ay)
        val oy = px.y[0]; val ox = py.x[0]
        var l = Float.MAX_VALUE; var t = Float.MAX_VALUE; var r = -Float.MAX_VALUE; var b = -Float.MAX_VALUE
        val xs = arrayListOf(ox); val ys = arrayListOf(oy)
        for (g in grid) {
            val p = Points(g)
            l = min(l, p.minX()); r = max(r, p.maxX()); t = min(t, p.minY()); b = max(b, p.maxY())
            if (p.minX() == p.maxX()) xs += p.x[0] else ys += p.y[0]
        }
        l = min(l, px.x[0]); b = max(b, py.y[0])
        val step = (gaps(xs) + gaps(ys)).minOrNull() ?: return null
        if (step <= 0f) return null
        val arrowLen = px.maxX() - r
        if (arrowLen <= 0f) return null
        val layout = AxesLayout(l, t, r, b, ox, oy, step)
        return AxesEdit(selection, layout, ax.brush, grid[0].brush, arrowLen, px.pressure)
    }

    private fun gaps(values: List<Float>): List<Float> {
        val sorted = values.sorted()
        val out = ArrayList<Float>()
        for (i in 1 until sorted.size) {
            val d = sorted[i] - sorted[i - 1]
            if (d > 1e-3f) out += d
        }
        return out
    }

    /** (x, y) moved away from the anchor (ax, ay) so a shape keeps at least [minSize] per side. */
    private fun awayFrom(ax: Float, ay: Float, x: Float, y: Float, minSize: Float): Pair<Float, Float> {
        fun push(a: Float, v: Float) = if (abs(v - a) >= minSize) v else a + (if (v >= a) minSize else -minSize)
        return push(ax, x) to push(ay, y)
    }

    private const val GRID_PRESSURE = 0.5f
    private const val LINE_TOLERANCE = 0.01f
    private const val MAX_PLOT_STROKES = 600
}
