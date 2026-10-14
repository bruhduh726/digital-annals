package cz.inknotes.pdf

import cz.inknotes.model.InkStroke

/**
 * Pages of a PDF stacked vertically for the canvas. Document coordinates are PDF points; page
 * `i` occupies `y in [top, top + height]`. Strokes are stored per page in page units (origin at
 * the page's top-left), see [PdfInk].
 */
class PageLayout(sizes: List<Pair<Float, Float>>, val gap: Float = GAP) {

    data class Slot(val index: Int, val width: Float, val height: Float, val top: Float) {
        val bottom: Float get() = top + height
    }

    val slots: List<Slot>
    val width: Float = sizes.maxOfOrNull { it.first } ?: 0f
    val totalHeight: Float

    init {
        var y = 0f
        slots = sizes.mapIndexed { i, (w, h) -> Slot(i, w, h, y).also { y += h + gap } }
        totalHeight = (y - gap).coerceAtLeast(0f)
    }

    val size: Int get() = slots.size

    /** Page containing document y, or the nearest one (gaps and beyond the ends). */
    fun pageAt(y: Float): Int {
        if (slots.isEmpty()) return -1
        for (s in slots) if (y < s.bottom + gap / 2) return s.index
        return slots.last().index
    }

    /** Pages intersecting the document range [y0, y1]. */
    fun visible(y0: Float, y1: Float): List<Slot> = slots.filter { it.bottom >= y0 && it.top <= y1 }

    /** Moves a stroke from document coordinates into page [index]'s units, or back ([dy] sign). */
    fun shift(stroke: InkStroke, dy: Float): InkStroke = stroke.copy(y = stroke.y.map { it + dy })

    fun shift(outline: FloatArray, dy: Float): FloatArray = FloatArray(outline.size) { i ->
        if (i % 2 == 1) outline[i] + dy else outline[i]
    }

    companion object {
        /** Space between pages on the canvas, in points. */
        const val GAP = 14f
    }
}
