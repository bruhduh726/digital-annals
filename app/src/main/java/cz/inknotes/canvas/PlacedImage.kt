package cz.inknotes.canvas

import android.graphics.Bitmap
import kotlin.math.cos
import kotlin.math.sin

/**
 * An image placed on the canvas, in document coordinates (absolute, like strokes: for a notebook
 * this already includes the page's vertical offset). Immutable like [androidx.ink.strokes.Stroke],
 * so moving, resizing or rotating one creates a new instance recorded via
 * [cz.inknotes.model.EditHistory.replace].
 *
 * [x], [y], [width] and [height] describe the image's box before [rotation] is applied, i.e. as it
 * would be if upright; [rotation] (radians, clockwise like [StrokeOps.rotate]) turns it around its
 * own centre without changing the stored pixels, so the original JPEG bytes stay exact.
 *
 * @property jpeg the exact bytes to (re-)embed in the PDF; never re-encoded after insertion, so
 *   saving repeatedly does not lose quality.
 */
class PlacedImage(
    val bitmap: Bitmap,
    val jpeg: ByteArray,
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float,
    val rotation: Float = 0f,
) {
    val centerX: Float get() = x + width / 2f
    val centerY: Float get() = y + height / 2f

    fun movedBy(dx: Float, dy: Float) = PlacedImage(bitmap, jpeg, x + dx, y + dy, width, height, rotation)

    /** Uniformly scales by [factor] around the fixed point ([anchorX], [anchorY]); keeps aspect ratio. */
    fun scaledBy(factor: Float, anchorX: Float, anchorY: Float): PlacedImage {
        val ncx = anchorX + (centerX - anchorX) * factor
        val ncy = anchorY + (centerY - anchorY) * factor
        val nw = width * factor
        val nh = height * factor
        return PlacedImage(bitmap, jpeg, ncx - nw / 2f, ncy - nh / 2f, nw, nh, rotation)
    }

    /** Rotates by [delta] radians around ([pivotX], [pivotY]); the box keeps its own size. */
    fun rotatedBy(delta: Float, pivotX: Float, pivotY: Float): PlacedImage {
        val dx = centerX - pivotX
        val dy = centerY - pivotY
        val c = cos(delta)
        val s = sin(delta)
        val ncx = pivotX + dx * c - dy * s
        val ncy = pivotY + dx * s + dy * c
        return PlacedImage(bitmap, jpeg, ncx - width / 2f, ncy - height / 2f, width, height, rotation + delta)
    }
}
