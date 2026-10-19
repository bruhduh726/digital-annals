package cz.inknotes.canvas

import android.graphics.Bitmap

/**
 * An image placed on the canvas, in document coordinates (absolute, like strokes: for a notebook
 * this already includes the page's vertical offset). Immutable like [androidx.ink.strokes.Stroke],
 * so moving one creates a new instance recorded via [cz.inknotes.model.EditHistory.replace].
 *
 * @property jpeg the exact bytes to (re-)embed in the PDF; never re-encoded after insertion, so
 *   saving repeatedly does not lose quality.
 */
class PlacedImage(val bitmap: Bitmap, val jpeg: ByteArray, val x: Float, val y: Float, val width: Float, val height: Float) {
    fun movedBy(dx: Float, dy: Float) = PlacedImage(bitmap, jpeg, x + dx, y + dy, width, height)
}
