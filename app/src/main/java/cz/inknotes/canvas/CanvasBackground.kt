package cz.inknotes.canvas

import android.graphics.Canvas

/** Draws what lies under the strokes (e.g. rendered PDF pages), in view coordinates. */
interface CanvasBackground {
    fun draw(canvas: Canvas, viewport: Viewport, viewWidth: Float, viewHeight: Float)

    /** Frees bitmaps and renderers when the background is replaced or the screen closes. */
    fun release() {}
}
