package cz.inknotes.canvas

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import androidx.ink.geometry.Box
import androidx.ink.rendering.android.canvas.CanvasStrokeRenderer
import androidx.ink.strokes.Stroke
import java.util.IdentityHashMap
import kotlin.math.ceil
import kotlin.math.floor

/**
 * The committed strokes, drawn per horizontal band of the document into bitmap tiles at the
 * current zoom. Panning only moves the tiles (as fast as an empty page); a tile is redrawn when its
 * strokes change (new strokes are drawn onto it incrementally) or, after zooming, once the view
 * has settled. Only bands near the view keep a tile, so memory does not grow with the document.
 * At high zoom, where few strokes are visible, strokes are drawn directly. Within a band strokes
 * keep their z-order.
 */
internal class StrokeBands(
    private val renderer: CanvasStrokeRenderer,
    /** Band height in document units. */
    private val bandHeight: Float,
    private val boundsOf: (Stroke) -> Box?,
    /** Strokes temporarily not drawn (erased in the current gesture, selection being dragged). */
    private val isHidden: (Stroke) -> Boolean,
) {
    private class Tile(val bitmap: Bitmap, val scale: Float, val left: Float, val top: Float)

    private class Band {
        var strokes: List<Stroke> = emptyList()
        /** Strokes added since the tile was drawn (drawn onto it without a full redraw). */
        var appended: List<Stroke> = emptyList()
        var dirty = true
        var tile: Tile? = null
        var xMin = Float.MAX_VALUE; var xMax = -Float.MAX_VALUE
        var yMin = Float.MAX_VALUE; var yMax = -Float.MAX_VALUE
    }

    private val bands = HashMap<Int, Band>()
    private val bandOf = IdentityHashMap<Stroke, Int>()
    private val strokeMatrix = Matrix()
    private val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dst = RectF()

    /** Call after every change of the stroke list (in z-order). */
    fun sync(items: List<Stroke>) {
        val lists = HashMap<Int, MutableList<Stroke>>()
        bandOf.clear()
        for (s in items) {
            val b = boundsOf(s) ?: continue
            val i = floor(b.yMin / bandHeight).toInt()
            lists.getOrPut(i) { ArrayList() } += s
            bandOf[s] = i
        }
        for (i in bands.keys - lists.keys) bands.remove(i)?.tile?.bitmap?.recycle()
        for ((i, list) in lists) {
            val band = bands.getOrPut(i) { Band() }
            val old = band.strokes
            if (sameStrokes(old, list)) continue
            if (!band.dirty && list.size > old.size && sameStrokes(old, list.subList(0, old.size))) {
                band.appended = band.appended + list.subList(old.size, list.size)
            } else {
                band.dirty = true
                band.appended = emptyList()
            }
            band.strokes = list
            band.xMin = Float.MAX_VALUE; band.xMax = -Float.MAX_VALUE
            band.yMin = Float.MAX_VALUE; band.yMax = -Float.MAX_VALUE
            for (s in list) boundsOf(s)?.let { b ->
                band.xMin = minOf(band.xMin, b.xMin); band.xMax = maxOf(band.xMax, b.xMax)
                band.yMin = minOf(band.yMin, b.yMin); band.yMax = maxOf(band.yMax, b.yMax)
            }
            // A new stroke outside the drawn tile needs a bigger tile.
            band.tile?.let { t -> if (band.xMin < t.left || band.yMin < t.top || band.xMax > t.left + t.bitmap.width / t.scale || band.yMax > t.top + t.bitmap.height / t.scale) band.dirty = true }
        }
    }

    /** The bands of [strokes] must be redrawn (their hidden state changed). */
    fun markDirty(strokes: Collection<Stroke>) {
        for (s in strokes) bandOf[s]?.let { bands[it]?.dirty = true }
    }

    /**
     * Draws the strokes in the visible document rectangle. With [settled] false (zooming in
     * progress) tiles drawn at another zoom are shown scaled instead of being redrawn.
     * Returns true if some tile is at another zoom (the caller should call again once settled).
     */
    fun draw(
        canvas: Canvas, docToView: Matrix, scale: Float, maxTileScale: Float, settled: Boolean,
        left: Float, top: Float, right: Float, bottom: Float,
    ): Boolean {
        val margin = bottom - top
        var stale = false
        val direct = scale > maxTileScale
        for (i in bands.keys.sorted()) {
            val band = bands.getValue(i)
            val near = band.yMax >= top - margin && band.yMin <= bottom + margin
            if (!near || direct) { dropTile(band); if (!near) continue }
            if (band.yMax < top || band.yMin > bottom || band.xMax < left || band.xMin > right) continue
            if (direct) { drawDirect(canvas, docToView, band.strokes); continue }
            var tile = band.tile
            if (tile == null || band.dirty || (settled && tile.scale != scale)) {
                tile = render(band, scale) ?: run { drawDirect(canvas, docToView, band.strokes); null }
                if (tile == null) continue
            } else if (band.appended.isNotEmpty()) {
                drawOnto(tile, band.appended)
            }
            band.appended = emptyList()
            if (tile.scale != scale) stale = true
            dst.set(tile.left, tile.top, tile.left + tile.bitmap.width / tile.scale, tile.top + tile.bitmap.height / tile.scale)
            docToView.mapRect(dst)
            canvas.drawBitmap(tile.bitmap, null, dst, tilePaint)
        }
        return stale
    }

    private fun drawDirect(canvas: Canvas, docToView: Matrix, strokes: List<Stroke>) {
        canvas.save()
        canvas.concat(docToView)
        for (s in strokes) if (!isHidden(s)) renderer.draw(canvas, s, docToView)
        canvas.restore()
    }

    /** Draws the band into a new tile at [scale]; null if it would be too large (drawn directly then). */
    private fun render(band: Band, scale: Float): Tile? {
        dropTile(band)
        band.dirty = false
        val left = band.xMin - PAD_UNITS / scale
        val top = band.yMin - PAD_UNITS / scale
        val w = ceil((band.xMax - band.xMin) * scale + 2 * PAD_UNITS).toInt().coerceAtLeast(1)
        val h = ceil((band.yMax - band.yMin) * scale + 2 * PAD_UNITS).toInt().coerceAtLeast(1)
        if (w.toLong() * h * 4 > MAX_TILE_BYTES) return null
        val tile = Tile(Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888), scale, left, top)
        band.tile = tile
        drawOnto(tile, band.strokes)
        return tile
    }

    private fun drawOnto(tile: Tile, strokes: List<Stroke>) {
        val c = Canvas(tile.bitmap)
        strokeMatrix.setTranslate(-tile.left, -tile.top)
        strokeMatrix.postScale(tile.scale, tile.scale)
        c.concat(strokeMatrix)
        for (s in strokes) if (!isHidden(s)) renderer.draw(c, s, strokeMatrix)
    }

    private fun dropTile(band: Band) {
        band.tile?.bitmap?.recycle()
        band.tile = null
        band.appended = emptyList()
    }

    fun release() {
        for (b in bands.values) b.tile?.bitmap?.recycle()
        bands.clear(); bandOf.clear()
    }

    private fun sameStrokes(a: List<Stroke>, b: List<Stroke>): Boolean {
        if (a.size != b.size) return false
        for (i in a.indices) if (a[i] !== b[i]) return false
        return true
    }

    private companion object {
        /** Tile margin in pixels, so anti-aliased edges are not cut. */
        const val PAD_UNITS = 2f
        const val MAX_TILE_BYTES = 24L * 1024 * 1024
    }
}
