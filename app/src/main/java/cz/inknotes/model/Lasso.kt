package cz.inknotes.model

/** Closed lasso polygon in document coordinates. */
class Lasso {
    private var xs = FloatArray(64)
    private var ys = FloatArray(64)
    var size = 0
        private set

    fun clear() {
        size = 0
    }

    fun add(x: Float, y: Float) {
        if (size == xs.size) {
            xs = xs.copyOf(size * 2)
            ys = ys.copyOf(size * 2)
        }
        xs[size] = x
        ys[size] = y
        size++
    }

    fun x(i: Int) = xs[i]
    fun y(i: Int) = ys[i]

    /** Even-odd point-in-polygon test; the polygon is implicitly closed. */
    fun contains(x: Float, y: Float): Boolean {
        if (size < 3) return false
        var inside = false
        var j = size - 1
        for (i in 0 until size) {
            val yi = ys[i]
            val yj = ys[j]
            if ((yi > y) != (yj > y)) {
                val xCross = xs[i] + (y - yi) / (yj - yi) * (xs[j] - xs[i])
                if (x < xCross) inside = !inside
            }
            j = i
        }
        return inside
    }

    /** True if at least [fraction] of the given points lie inside. */
    fun selects(pointCount: Int, fraction: Float = DEFAULT_FRACTION, point: (Int, FloatArray) -> Unit): Boolean {
        if (pointCount == 0 || size < 3) return false
        val needed = (pointCount * fraction).coerceAtLeast(1f)
        val p = FloatArray(2)
        var inside = 0
        for (i in 0 until pointCount) {
            point(i, p)
            if (contains(p[0], p[1])) {
                inside++
                if (inside >= needed) return true
            }
            // Early exit when the remaining points cannot reach the threshold.
            if (inside + (pointCount - i - 1) < needed) return false
        }
        return false
    }

    companion object {
        const val DEFAULT_FRACTION = 0.6f
    }
}
