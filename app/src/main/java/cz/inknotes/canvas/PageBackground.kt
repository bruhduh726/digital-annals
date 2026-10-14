package cz.inknotes.canvas

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

enum class BackgroundStyle { NONE, DOTS, LINES, GRID }

data class PageBackground(val style: BackgroundStyle = BackgroundStyle.DOTS, val spacingMm: Float = 5f) {
    companion object {
        val SPACINGS_MM = listOf(3f, 5f, 7f, 10f)
    }
}

/** Draws the page area, the area outside it, and the dot/line pattern in view coordinates. */
class PageBackgroundRenderer {
    private val outsidePaint = Paint().apply { color = 0xFFE6E6E6.toInt() }
    private val pagePaint = Paint().apply { color = Color.WHITE }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFA8A8A8.toInt()
        strokeCap = Paint.Cap.ROUND
    }
    private val linePaint = Paint().apply {
        color = 0xFFD5DCE6.toInt()
        strokeWidth = 1f
    }
    private var points = FloatArray(0)

    fun draw(canvas: Canvas, vp: Viewport, background: PageBackground, unitsPerMm: Float, viewW: Float, viewH: Float) {
        val pageLeft = vp.toViewX(0f)
        val pageRight = vp.toViewX(vp.pageWidth)
        val pageTop = max(0f, vp.toViewY(0f))
        canvas.drawRect(0f, 0f, viewW, viewH, outsidePaint)
        canvas.drawRect(max(0f, pageLeft), pageTop, min(viewW, pageRight), viewH, pagePaint)

        if (background.style == BackgroundStyle.NONE) return
        val spacing = background.spacingMm * unitsPerMm
        val spacingPx = spacing * vp.scale
        if (spacingPx < MIN_SPACING_PX) return

        val docLeft = max(0f, vp.toDocX(0f))
        val docRight = min(vp.pageWidth, vp.toDocX(viewW))
        val docTop = max(0f, vp.toDocY(0f))
        val docBottom = vp.toDocY(viewH)
        val firstCol = ceil(docLeft / spacing).toInt()
        val lastCol = (docRight / spacing).toInt()
        val firstRow = ceil(docTop / spacing).toInt()
        val lastRow = (docBottom / spacing).toInt()
        val left = max(0f, pageLeft)
        val right = min(viewW, pageRight)

        when (background.style) {
            BackgroundStyle.DOTS -> {
                val cols = lastCol - firstCol + 1
                val rows = lastRow - firstRow + 1
                if (cols <= 0 || rows <= 0) return
                val n = cols * rows * 2
                if (points.size < n) points = FloatArray(n)
                var k = 0
                for (r in firstRow..lastRow) {
                    val y = vp.toViewY(r * spacing)
                    for (c in firstCol..lastCol) {
                        points[k++] = vp.toViewX(c * spacing)
                        points[k++] = y
                    }
                }
                dotPaint.strokeWidth = (DOT_DIAMETER_MM * unitsPerMm * vp.scale).coerceIn(2f, 5f)
                canvas.drawPoints(points, 0, k, dotPaint)
            }
            BackgroundStyle.LINES, BackgroundStyle.GRID -> {
                for (r in firstRow..lastRow) {
                    val y = vp.toViewY(r * spacing)
                    canvas.drawLine(left, y, right, y, linePaint)
                }
                if (background.style == BackgroundStyle.GRID) {
                    for (c in firstCol..lastCol) {
                        val x = vp.toViewX(c * spacing)
                        canvas.drawLine(x, pageTop, x, viewH, linePaint)
                    }
                }
            }
            BackgroundStyle.NONE -> Unit
        }
    }

    private companion object {
        const val MIN_SPACING_PX = 6f
        const val DOT_DIAMETER_MM = 0.5f
    }
}
