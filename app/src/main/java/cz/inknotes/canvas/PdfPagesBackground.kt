package cz.inknotes.canvas

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import android.util.LruCache
import cz.inknotes.pdf.PageLayout
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * PDF pages under the ink, rendered by Android's [PdfRenderer] on a background thread:
 *  - a "base" bitmap per page at a bit below fit-width resolution, LRU-cached (shown while
 *    scrolling and zooming), plus neighbours prefetched;
 *  - a "detail" bitmap of exactly the visible area at the current zoom, rendered once panning or
 *    zooming has paused for [SETTLE_MS], so text and grids are sharp at any zoom.
 * [PdfRenderer] does not draw annotations, so stored ink is drawn by the canvas itself.
 */
class PdfPagesBackground(
    file: File,
    private val layout: PageLayout,
    /** Called on the main thread when a new bitmap is ready (the canvas should redraw). */
    private val onUpdated: () -> Unit,
) : CanvasBackground {

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "pdf-pages").apply { isDaemon = true } }
    private val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    private val renderer = PdfRenderer(fd) // used only on [worker]

    private val outside = Paint().apply { color = 0xFFDADCE0.toInt() }
    private val paper = Paint().apply { color = Color.WHITE }
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val rect = RectF()

    private var baseScale = 0f
    private val base = object : LruCache<Int, Bitmap>(BASE_CACHE_BYTES) {
        override fun sizeOf(key: Int, value: Bitmap) = value.byteCount
    }
    private val pending = HashSet<Int>()

    private class Detail(val bitmap: Bitmap, val scale: Float, val tx: Float, val ty: Float)

    private var detail: Detail? = null
    private var detailRequest = 0
    private var lastScale = Float.NaN
    private var lastTx = Float.NaN
    private var lastTy = Float.NaN
    @Volatile private var released = false

    override fun draw(canvas: Canvas, viewport: Viewport, viewWidth: Float, viewHeight: Float) {
        updateBaseScale(viewport, viewWidth)
        canvas.drawRect(0f, 0f, viewWidth, viewHeight, outside)
        val top = viewport.toDocY(0f)
        val bottom = viewport.toDocY(viewHeight)
        val visible = layout.visible(top, bottom)
        for (slot in visible) {
            rect.set(viewport.toViewX(0f), viewport.toViewY(slot.top), viewport.toViewX(slot.width), viewport.toViewY(slot.bottom))
            canvas.drawRect(rect, paper)
            val bmp = base.get(slot.index)
            if (bmp != null) canvas.drawBitmap(bmp, null, rect, bitmapPaint) else requestBase(slot.index)
        }
        // Prefetch the neighbours so scrolling rarely shows blank paper.
        visible.firstOrNull()?.let { if (it.index > 0) requestBase(it.index - 1) }
        visible.lastOrNull()?.let { if (it.index < layout.size - 1) requestBase(it.index + 1) }

        val d = detail
        val moved = viewport.scale != lastScale || viewport.tx != lastTx || viewport.ty != lastTy
        if (moved) {
            lastScale = viewport.scale; lastTx = viewport.tx; lastTy = viewport.ty
            scheduleDetail(viewport, viewWidth, viewHeight)
        }
        if (d != null && d.scale == viewport.scale && abs(d.tx - viewport.tx) < 0.5f && abs(d.ty - viewport.ty) < 0.5f) {
            canvas.drawBitmap(d.bitmap, 0f, 0f, null)
        }
    }

    private fun updateBaseScale(viewport: Viewport, viewWidth: Float) {
        val s = (viewWidth / layout.width * BASE_FRACTION).coerceAtMost(MAX_BASE_WIDTH_PX / layout.width)
        if (abs(s - baseScale) > 0.01f) {
            baseScale = s
            base.evictAll()
        }
    }

    private fun requestBase(index: Int) {
        // Already rendered: without this, prefetching a neighbour re-rendered it on every frame
        // (each render redraws, which prefetches again), churning ~13 MB bitmaps at frame rate.
        if (base.get(index) != null) return
        if (!pending.add(index)) return
        val scale = baseScale
        worker.execute {
            val bmp = runCatching { render(index, scale) }.onFailure { Log.w(TAG, "render page $index", it) }.getOrNull()
            main.post {
                pending.remove(index)
                if (bmp != null && !released && scale == baseScale) {
                    base.put(index, bmp)
                    onUpdated()
                }
            }
        }
    }

    private fun render(index: Int, scale: Float): Bitmap? {
        if (released) return null
        val slot = layout.slots[index]
        val bmp = Bitmap.createBitmap((slot.width * scale).roundToInt().coerceAtLeast(1), (slot.height * scale).roundToInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.WHITE)
        renderer.openPage(index).use { page ->
            page.render(bmp, null, Matrix().apply { setScale(bmp.width / page.width.toFloat(), bmp.height / page.height.toFloat()) }, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        }
        return bmp
    }

    /** Re-renders the visible area at the exact zoom once the view has been still for a moment. */
    private fun scheduleDetail(viewport: Viewport, viewWidth: Float, viewHeight: Float) {
        val request = ++detailRequest
        main.removeCallbacksAndMessages(DETAIL_TOKEN)
        main.postAtTime({
            if (request != detailRequest || released) return@postAtTime
            val scale = viewport.scale
            val tx = viewport.tx
            val ty = viewport.ty
            if (scale <= baseScale * 1.05f) {
                detail = null // the base bitmaps are sharp enough
                return@postAtTime
            }
            val w = viewWidth.toInt()
            val h = viewHeight.toInt()
            val slots = layout.visible(viewport.toDocY(0f), viewport.toDocY(viewHeight))
            worker.execute {
                if (request != detailRequest || released) return@execute
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                runCatching {
                    for (slot in slots) {
                        renderer.openPage(slot.index).use { page ->
                            // Page units -> view pixels; points are what PdfRenderer pages measure in.
                            val m = Matrix().apply {
                                setScale(slot.width / page.width * scale, slot.height / page.height * scale)
                                postTranslate(tx, slot.top * scale + ty)
                            }
                            page.render(bmp, null, m, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        }
                    }
                }.onFailure { Log.w(TAG, "detail render", it) }
                main.post {
                    if (request == detailRequest && !released) {
                        detail?.bitmap?.recycle()
                        detail = Detail(bmp, scale, tx, ty)
                        onUpdated()
                    } else bmp.recycle()
                }
            }
        }, DETAIL_TOKEN, android.os.SystemClock.uptimeMillis() + SETTLE_MS)
    }

    /**
     * The document [region] rendered at [scale] pixels per point, white between and around the
     * pages (for the snippet tool). Blocks until done: call it off the main thread.
     */
    fun renderRegion(region: RectF, scale: Float): Bitmap = worker.submit(Callable {
        val bmp = Bitmap.createBitmap(
            (region.width() * scale).roundToInt().coerceAtLeast(1), (region.height() * scale).roundToInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888,
        )
        bmp.eraseColor(Color.WHITE)
        for (slot in layout.visible(region.top, region.bottom)) {
            renderer.openPage(slot.index).use { page ->
                val m = Matrix().apply {
                    setScale(slot.width / page.width * scale, slot.height / page.height * scale)
                    postTranslate(-region.left * scale, (slot.top - region.top) * scale)
                }
                page.render(bmp, null, m, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            }
        }
        bmp
    }).get()

    override fun release() {
        released = true
        main.removeCallbacksAndMessages(DETAIL_TOKEN)
        worker.execute {
            runCatching { renderer.close() }
            runCatching { fd.close() }
        }
        worker.shutdown()
        base.evictAll()
        detail = null
    }

    private companion object {
        const val TAG = "InkNotes"
        const val SETTLE_MS = 220L
        /** Base bitmaps slightly below fit width keep memory down; the detail layer adds sharpness. */
        const val BASE_FRACTION = 0.75f
        const val MAX_BASE_WIDTH_PX = 1600f
        const val BASE_CACHE_BYTES = 64 * 1024 * 1024
        val DETAIL_TOKEN = Any()
    }
}
