package cz.inknotes.canvas

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import android.util.Log
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import androidx.input.motionprediction.MotionEventPredictor
import androidx.ink.authoring.InProgressStrokeId
import androidx.ink.authoring.InProgressStrokesFinishedListener
import androidx.ink.authoring.InProgressStrokesView
import androidx.ink.brush.Brush
import androidx.ink.brush.StockBrushes
import androidx.ink.geometry.Box
import androidx.ink.geometry.ImmutableBox
import androidx.ink.geometry.ImmutableParallelogram
import androidx.ink.geometry.ImmutableSegment
import androidx.ink.geometry.ImmutableVec
import androidx.ink.rendering.android.canvas.CanvasStrokeRenderer
import androidx.ink.strokes.Stroke
import androidx.ink.strokes.StrokeInput
import cz.inknotes.model.AxesLayout
import cz.inknotes.model.EditHistory
import cz.inknotes.model.Lasso
import cz.inknotes.model.LineAngle
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Drawing surface, bottom to top:
 *  1. committed layer: page background and committed strokes (redrawn only when they change)
 *  2. overlay layer: line preview, lasso, selection box and dragged strokes, eraser cursor
 *     (cheap to redraw on every pen move)
 *  3. Jetpack Ink's front-buffered [InProgressStrokesView]
 *
 * Pen input, decided per gesture (see [Mode]):
 *  - lower side button ([ERASE_BUTTON]) or the eraser end: whole-stroke eraser
 *  - upper side button ([LASSO_BUTTON]): lasso select
 *  - otherwise the selected [Tool]; a pen-down inside an existing selection moves it
 *  - holding the pen still at the end of an ink stroke snaps it to a straight line
 * The Lenovo pen often reports a held button only after ACTION_DOWN, so a button that appears
 * within [LATE_BUTTON_MS] switches the gesture retroactively.
 *
 * Finger input pans/zooms/double-tap-fits unless [locked], a pen gesture is active, or the pen
 * hovers nearby (palm rejection). ACTION_CANCEL and FLAG_CANCELED discard the pen gesture.
 *
 * Strokes are stored in document units ([Viewport]); view pixels never reach the model.
 */
@SuppressLint("ViewConstructor")
class InkCanvasView(
    context: Context,
    /** Page width in document units: 1000 for sketches, PDF points for notebooks. */
    pageWidth: Float = SKETCH_PAGE_WIDTH,
    /** Document units per millimetre (for grid spacing and pen sizes). */
    val unitsPerMm: Float = SKETCH_PAGE_WIDTH / SKETCH_PAGE_WIDTH_MM,
) : FrameLayout(context) {

    enum class Tool { PEN, LINE, SHAPE, ERASER, SELECT, SNIP }

    private enum class Mode { NONE, INK, LINE, SHAPE, ERASE, LASSO, MOVE, RESIZE, ROTATE, RESHAPE, IMAGE_DRAG, SNIP }

    /** Whether an active RESIZE/ROTATE gesture is reshaping the stroke [selection] or [selectedImage]. */
    private enum class HandleTarget { NONE, STROKES, IMAGE }

    /** A handle on the selection's bounding box, or [NONE] (not touching one). */
    private enum class Handle { NONE, TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT, ROTATE }

    var tool = Tool.PEN
        set(value) {
            field = value
            if (value == Tool.ERASER) clearSelection()
            overlay.invalidate()
        }
    var penColor: Int = Color.BLACK

    /** What [Tool.SHAPE] draws. */
    var shapeTool = Shapes.Tool.RECT

    /** Grid spacing of new plots, in millimetres. */
    var plotStepMm = 5f

    /** Pen width in document units. */
    var penSize: Float = 2.5f
    var usePrediction = true
    var holdToStraighten = true
    var locked = false
    var pageBackground = PageBackground()
        set(value) {
            if (field != value) {
                field = value
                committed.invalidate()
            }
        }

    /** Eraser radius in view pixels (constant on screen regardless of zoom). */
    var eraserRadiusPx = 14f

    /** (canUndo, canRedo) */
    var onHistoryChanged: ((Boolean, Boolean) -> Unit)? = null

    /** Number of selected strokes (0 = no selection). */
    var onSelectionChanged: ((Int) -> Unit)? = null

    /** An image was selected or deselected (tap it, in Select mode, to select; Delete to remove). */
    var onImageSelected: ((Boolean) -> Unit)? = null

    /** [Tool.SNIP] dragged out this document rectangle. */
    var onSnip: ((RectF) -> Unit)? = null

    /** A placed image was added, moved or deleted. */
    var onImagesChanged: (() -> Unit)? = null

    val history = EditHistory<Stroke>()

    /** Images placed on the page (notebooks only); empty and unused for sketches. */
    val images = EditHistory<PlacedImage>()
    val viewport = Viewport(pageWidth)

    /** Pen sizes are chosen in sketch units; multiply by this to get this canvas's units. */
    val penUnitScale: Float get() = unitsPerMm / (SKETCH_PAGE_WIDTH / SKETCH_PAGE_WIDTH_MM)

    /** Draws what is under the strokes; null = the sketch page with [pageBackground]. */
    var canvasBackground: CanvasBackground? = null
        set(value) {
            field?.release()
            field = value
            committed.invalidate()
        }

    /** Called after every pan or zoom (e.g. to update a page indicator). */
    var onViewportChanged: (() -> Unit)? = null

    /** A finger tapped the background (not a drag/pinch/double-tap); e.g. collapse the toolbar. */
    var onBackgroundTap: (() -> Unit)? = null

    private val renderer = CanvasStrokeRenderer.create()
    private val brushFamily = StockBrushes.pressurePen()
    private val docToView = Matrix()
    private val viewToDoc = Matrix()
    private val scratchMatrix = Matrix()
    private val matrixValues = FloatArray(9)
    private val backgroundRenderer = PageBackgroundRenderer()

    private val committed = CommittedLayer(context)
    private val overlay = OverlayLayer(context)
    /** Replaced by a fresh one whenever the window is hidden, see [onWindowVisibilityChanged]. */
    private var inProgress = newInProgressView()
    private val predictor = MotionEventPredictor.newInstance(this)
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    // Active pen gesture
    private var mode = Mode.NONE
    private var activePointerId = INVALID
    private var gestureStartTime = 0L
    private var startViewX = 0f
    private var startViewY = 0f
    private var lastPenX = 0f
    private var lastPenY = 0f
    private var pathLengthPx = 0f
    private var pressureSum = 0f
    private var pressureCount = 0

    // INK
    private var activeStrokeId: InProgressStrokeId? = null
    private var activeBrush: Brush? = null
    private var holdAnchorX = 0f
    private var holdAnchorY = 0f
    private val holdRunnable = Runnable { onPenHeldStill() }

    // LINE (document coordinates)
    private var lineStartX = 0f
    private var lineStartY = 0f
    private var linePreview: Stroke? = null
    private var lineAngle = LineAngle.Result(0f, 0f, 0f, false)

    // Shapes: the stroke(s) being drawn or reshaped, and the reshape grabbed by a handle.
    /** Drawn as plain lines while the pen moves; turned into ink strokes when it lifts. */
    private var shapePreview: List<Shapes.Outline>? = null
    private var reshapeEdit: Shapes.Edit? = null
    private var reshapeHandle = -1
    private var shapeEditKey = 0L
    private var shapeEditCache: Shapes.Edit? = null
    /** Handles of [shapePreview] while reshaping (document x, y pairs). */
    private var previewHandles: FloatArray? = null
    /** The plot being drawn, so the preview is rebuilt only when its snapped layout changes. */
    private var axesPreviewLayout: AxesLayout? = null

    /**
     * Line and shape previews follow the pen once per frame, not once per input event: the pen
     * reports several times per frame, and each rebuild tessellates whole strokes (a plot's grid
     * can be a hundred of them). Where the pen is going ([MotionEventPredictor]) is what the next
     * frame shows, as for ink; the real end point is used when the pen lifts.
     */
    private var previewPending = false
    private var previewX = 0f
    private var previewY = 0f

    /** The region being snipped (document units), while [Mode.SNIP] runs. */
    private val snipRect = RectF()

    // ERASE
    private val erasedInGesture = identitySet()
    private var lastEraseX = 0f
    private var lastEraseY = 0f

    // LASSO / selection
    private val lasso = Lasso()
    private val selection = identitySet()
    private var dragging = false
    private var dragDx = 0f
    private var dragDy = 0f
    private var grabbedHandle = Handle.NONE
    private var handleTarget = HandleTarget.NONE

    // IMAGE_DRAG (reuses dragging/dragDx/dragDy above, modes are mutually exclusive)
    private var selectedImage: PlacedImage? = null
    private var draggedImage: PlacedImage? = null
    private val imagePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val imageDst = RectF()

    // RESIZE (uniform scale from a corner handle, anchored at the opposite corner)
    private var resizeAnchorX = 0f
    private var resizeAnchorY = 0f
    private var resizeInitialDist = 1f
    private var resizeFactor = 1f

    // ROTATE (around the selection's centre)
    private var rotateCenterX = 0f
    private var rotateCenterY = 0f
    private var rotateInitialAngle = 0f
    private var rotateDelta = 0f
    private val docSpaceTransform = Matrix()

    // Pen hover tracking for palm rejection
    private var penHovering = false
    private var lastPenHoverMs = 0L
    private var cursorX = Float.NaN
    private var cursorY = Float.NaN

    // Fingers that started while the pen was near or active; ignored until lifted.
    private val ignoredFingers = HashSet<Int>()
    private val fingers = FingerNavigator(touchSlop, object : FingerNavigator.Listener {
        override fun onPan(dx: Float, dy: Float) {
            viewport.panBy(dx, dy)
            onViewportChanged()
        }

        override fun onZoom(factor: Float, focusX: Float, focusY: Float) {
            viewport.zoomBy(factor, focusX, focusY)
            onViewportChanged()
        }

        override fun onDoubleTap(x: Float, y: Float) {
            viewport.fitWidth(y)
            onViewportChanged()
        }

        override fun onTap(x: Float, y: Float) {
            onBackgroundTap?.invoke()
        }

        override fun onTwoFingerDoubleTap(x: Float, y: Float) {
            undo()
        }
    })

    private val boundsCache = IdentityHashMap<Stroke, Box>()
    private var lastViewportChangeMs = 0L
    /** Committed strokes as display lists per band of half a page width. */
    private val bands = StrokeBands(renderer, viewport.pageWidth / 2f, ::boundsOf) { it in erasedInGesture || (transformingSelection && it in selection) }
    private var lastButtonState = 0

    init {
        addView(committed, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(overlay, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        attachInProgress()
        history.listener = {
            val live = identitySet().apply { addAll(history.items) }
            boundsCache.keys.retainAll(live)
            bands.sync(history.items)
            if (selection.retainAll(live)) onSelectionChanged?.invoke(selection.size)
            invalidateLayers()
            onHistoryChanged?.invoke(history.canUndo, history.canRedo)
        }
        images.listener = {
            if (selectedImage != null && selectedImage !in images.items) clearImageSelection()
            committed.invalidate()
            onImagesChanged?.invoke()
        }
    }

    // ---------------------------------------------------------------- commands

    fun undo() {
        if (mode != Mode.NONE) return
        clearSelection()
        history.undo()
    }

    fun redo() {
        if (mode != Mode.NONE) return
        clearSelection()
        history.redo()
    }

    /** Redraws the background layer, e.g. when a page bitmap finished rendering. */
    fun redrawBackground() = committed.invalidate()

    /** Document x and y at the centre of the view (e.g. where to place a newly inserted image). */
    val centerDocX: Float get() = viewport.toDocX(width / 2f)
    val centerDocY: Float get() = viewport.toDocY(height / 2f)

    /** Scrolls so document y [docY] is at the top of the view (keeps the zoom). */
    fun scrollToDocY(docY: Float) {
        viewport.panBy(0f, -viewport.toViewY(docY))
        onViewportChanged()
    }

    /** Shows the given document rectangle (from the PC live viewer); ignored while drawing. */
    fun showDocRect(x: Float, y: Float, width: Float, height: Float) {
        if (mode != Mode.NONE) return
        viewport.showRect(x, y, width, height)
        onViewportChanged()
    }

    /** Replaces all strokes (e.g. after opening a file); clears undo history. */
    fun loadStrokes(strokes: List<Stroke>) {
        clearSelection()
        history.reset(strokes)
    }

    /** Snapshot of the committed strokes in z-order. */
    fun strokesSnapshot(): List<Stroke> = history.items.toList()

    /** True while a pen gesture is in progress (its stroke is not committed yet). */
    val isDrawing: Boolean get() = mode != Mode.NONE

    fun fitWidth() {
        viewport.fitWidth(height / 2f)
        onViewportChanged()
    }

    val hasSelection: Boolean get() = selection.isNotEmpty()

    fun clearSelection() {
        if (selection.isEmpty()) return
        selection.clear()
        overlay.invalidate()
        onSelectionChanged?.invoke(0)
    }

    fun deleteSelection() {
        if (mode != Mode.NONE || selection.isEmpty()) return
        history.remove(selection.toList())
    }

    // ---------------------------------------------------------------- placed images

    /** Replaces all placed images (e.g. after opening a file); clears undo history and selection. */
    fun loadImages(list: List<PlacedImage>) {
        clearImageSelection()
        images.reset(list)
    }

    /** Snapshot of the placed images in z-order. */
    fun imagesSnapshot(): List<PlacedImage> = images.items.toList()

    /** Adds [image] on top, undoably; [select] it to move it right away. */
    fun addImage(image: PlacedImage, select: Boolean = false) {
        if (mode != Mode.NONE) return
        images.add(listOf(image))
        if (select) {
            clearSelection()
            selectedImage = image
            onImageSelected?.invoke(true)
            overlay.invalidate()
        }
    }

    /**
     * Draws the placed images and ink inside the document [region] onto [target], at [scale]
     * pixels per document unit with the region's top-left at (0, 0) (for the snippet tool).
     */
    fun drawRegion(target: Canvas, region: RectF, scale: Float) {
        val m = Matrix().apply { setTranslate(-region.left, -region.top); postScale(scale, scale) }
        target.save()
        target.concat(m)
        for (img in images.items) {
            if (!imageIntersects(img, region.left, region.top, region.right, region.bottom)) continue
            target.save()
            target.translate(img.centerX, img.centerY)
            target.rotate(Math.toDegrees(img.rotation.toDouble()).toFloat())
            imageDst.set(-img.width / 2f, -img.height / 2f, img.width / 2f, img.height / 2f)
            target.drawBitmap(img.bitmap, null, imageDst, imagePaint)
            target.restore()
        }
        for (stroke in history.items) {
            val b = boundsOf(stroke) ?: continue
            if (b.xMax < region.left || b.xMin > region.right || b.yMax < region.top || b.yMin > region.bottom) continue
            renderer.draw(target, stroke, m)
        }
        target.restore()
    }

    val hasImageSelection: Boolean get() = selectedImage != null

    fun clearImageSelection() {
        if (selectedImage == null) return
        selectedImage = null
        overlay.invalidate()
        onImageSelected?.invoke(false)
    }

    fun deleteSelectedImage() {
        if (mode != Mode.NONE) return
        val img = selectedImage ?: return
        images.remove(listOf(img))
        clearImageSelection()
    }

    /** The topmost placed image under this document point, or null. */
    private fun imageAt(docX: Float, docY: Float): PlacedImage? =
        images.items.asReversed().firstOrNull { pointInImage(docX, docY, it) }

    private fun pointInImage(docX: Float, docY: Float, img: PlacedImage): Boolean {
        if (img.rotation == 0f) return docX in img.x..(img.x + img.width) && docY in img.y..(img.y + img.height)
        // Undo the rotation around the image's centre, then test against its local axis-aligned box.
        val dx = docX - img.centerX; val dy = docY - img.centerY
        val c = cos(-img.rotation); val s = sin(-img.rotation)
        val lx = dx * c - dy * s; val ly = dx * s + dy * c
        return lx in -img.width / 2f..img.width / 2f && ly in -img.height / 2f..img.height / 2f
    }

    /** The image's 4 corners (top-left, top-right, bottom-right, bottom-left) in document space. */
    private fun imageCorners(img: PlacedImage): Array<Pair<Float, Float>> {
        val hw = img.width / 2f; val hh = img.height / 2f
        val c = cos(img.rotation); val s = sin(img.rotation)
        val cx = img.centerX; val cy = img.centerY
        fun place(lx: Float, ly: Float) = (cx + lx * c - ly * s) to (cy + lx * s + ly * c)
        return arrayOf(place(-hw, -hh), place(hw, -hh), place(hw, hh), place(-hw, hh))
    }

    /** True if [img]'s (rotated) bounding box overlaps the given document-space rectangle. */
    private fun imageIntersects(img: PlacedImage, left: Float, top: Float, right: Float, bottom: Float): Boolean {
        if (img.rotation == 0f) {
            return img.x + img.width >= left && img.x <= right && img.y + img.height >= top && img.y <= bottom
        }
        val corners = imageCorners(img)
        val minX = corners.minOf { it.first }; val maxX = corners.maxOf { it.first }
        val minY = corners.minOf { it.second }; val maxY = corners.maxOf { it.second }
        return maxX >= left && minX <= right && maxY >= top && minY <= bottom
    }

    /** The corner or rotate handle of the selected image at this view point, or [Handle.NONE]. */
    private fun imageHandleAt(vx: Float, vy: Float, img: PlacedImage): Handle {
        val tol = HANDLE_HIT_PX
        val (tl, tr, br, bl) = imageCorners(img).map { (x, y) -> viewport.toViewX(x) to viewport.toViewY(y) }
        val corners = listOf(Handle.TOP_LEFT to tl, Handle.TOP_RIGHT to tr, Handle.BOTTOM_RIGHT to br, Handle.BOTTOM_LEFT to bl)
        for ((h, p) in corners) if (hypot(vx - p.first, vy - p.second) <= tol) return h
        // Rotate handle: offset from the (rotated) top edge's midpoint, along the box's own "up" direction.
        val c = cos(img.rotation); val s = sin(img.rotation)
        val midTopX = (tl.first + tr.first) / 2f; val midTopY = (tl.second + tr.second) / 2f
        val rotX = midTopX + s * ROTATE_HANDLE_OFFSET_PX; val rotY = midTopY - c * ROTATE_HANDLE_OFFSET_PX
        return if (hypot(vx - rotX, vy - rotY) <= tol) Handle.ROTATE else Handle.NONE
    }

    /** The fixed point a resize keeps in place for an image: the corner opposite the one grabbed. */
    private fun imageAnchorFor(handle: Handle, img: PlacedImage): Pair<Float, Float> {
        val hw = img.width / 2f; val hh = img.height / 2f
        val (lx, ly) = when (handle) {
            Handle.TOP_LEFT -> hw to hh
            Handle.TOP_RIGHT -> -hw to hh
            Handle.BOTTOM_LEFT -> hw to -hh
            Handle.BOTTOM_RIGHT -> -hw to -hh
            else -> 0f to 0f
        }
        val c = cos(img.rotation); val s = sin(img.rotation)
        return (img.centerX + lx * c - ly * s) to (img.centerY + lx * s + ly * c)
    }

    /** Adds an offset copy of the selection on top and selects the copy, ready to be dragged. */
    /** Adds strokes in one undoable step (e.g. restored from a rescue copy). */
    fun addStrokes(strokes: List<Stroke>) {
        if (mode != Mode.NONE || strokes.isEmpty()) return
        clearSelection()
        history.add(strokes)
    }

    fun copySelection() {
        if (mode != Mode.NONE || selection.isEmpty()) return
        val offset = COPY_OFFSET_PX / viewport.scale
        // Copy in z-order so overlapping strokes keep their relative stacking.
        val copies = history.items.filter { it in selection }.map { StrokeOps.translate(it, offset, offset) }
        history.add(copies)
        selection.clear()
        selection.addAll(copies)
        onSelectionChanged?.invoke(selection.size)
        overlay.invalidate()
    }

    fun recolorSelection(argb: Int) = transformSelection { StrokeOps.recolor(it, argb) }

    fun resizeSelection(size: Float) = transformSelection { StrokeOps.resize(it, size) }

    private fun transformSelection(transform: (Stroke) -> Stroke) {
        if (mode != Mode.NONE) return
        replaceSelection(transform)
    }

    /** Replaces every selected stroke by its transformed copy in one undoable step. */
    private fun replaceSelection(transform: (Stroke) -> Stroke) {
        if (selection.isEmpty()) return
        val replacements = IdentityHashMap<Stroke, Stroke>()
        for (s in selection) {
            val t = transform(s)
            if (t !== s) replacements[s] = t
        }
        if (replacements.isEmpty()) return
        history.replace(replacements)
        selection.addAll(replacements.values)
        onSelectionChanged?.invoke(selection.size)
        overlay.invalidate()
    }

    /** True if the pen is hovering or left hover range very recently. */
    fun isPenNearby(): Boolean =
        penHovering || SystemClock.uptimeMillis() - lastPenHoverMs < PEN_NEARBY_GRACE_MS

    private fun newInProgressView() = InProgressStrokesView(context).also { view ->
        view.addFinishedStrokesListener(object : InProgressStrokesFinishedListener {
            override fun onStrokesFinished(strokes: Map<InProgressStrokeId, Stroke>) {
                history.add(strokes.values)
                view.removeFinishedStrokes(strokes.keys)
                removeCallbacks(reclaimNative)
                postDelayed(reclaimNative, RECLAIM_DELAY_MS)
            }
        })
    }

    private fun attachInProgress() {
        if (inProgress.parent != null) return
        addView(inProgress, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        inProgress.eagerInit()
    }

    /**
     * Ink's front-buffered SurfaceView sometimes never confirms its redraw after the screen was off
     * for a while; the window then stays DRAW_PENDING behind the untouchable task snapshot and the
     * app looks frozen. So it is dropped while the window is hidden and a fresh one is added only
     * after the window's first frame is on screen, when nothing waits for it any more.
     */
    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility != VISIBLE) {
            if (inProgress.parent == null) return
            cancelGesture()
            val old = inProgress
            old.getFinishedStrokes().takeIf { it.isNotEmpty() }?.let { history.add(it.values) }
            old.clearFinishedStrokesListeners()
            removeView(old)
            inProgress = newInProgressView()
        } else if (inProgress.parent == null) {
            viewTreeObserver.registerFrameCommitCallback { post { attachInProgress() } }
            invalidate()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        viewport.setViewSize(w.toFloat(), h.toFloat())
        onViewportChanged()
    }

    private fun onViewportChanged() {
        lastViewportChangeMs = SystemClock.uptimeMillis()
        viewport.docToViewValues(matrixValues)
        docToView.setValues(matrixValues)
        docToView.invert(viewToDoc)
        invalidateLayers()
        onViewportChanged?.invoke()
    }

    private fun invalidateLayers() {
        committed.invalidate()
        overlay.invalidate()
    }

    // ---------------------------------------------------------------- input routing

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        logButtons("touch", event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val index = event.actionIndex
                val id = event.getPointerId(index)
                if (isPen(event, index)) {
                    if (activePointerId == INVALID) {
                        fingers.abort()
                        beginGesture(event, index)
                    }
                } else if (locked || activePointerId != INVALID || isPenNearby()) {
                    ignoredFingers.add(id)
                } else {
                    fingers.pointerDown(id, event.getX(index), event.getY(index), event.eventTime)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (activePointerId != INVALID) continueGesture(event)
                if (fingers.isActive) fingers.move(event)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val id = event.getPointerId(event.actionIndex)
                when {
                    id == activePointerId ->
                        if (event.flags and MotionEvent.FLAG_CANCELED != 0) cancelGesture() else endGesture(event)
                    fingers.tracks(id) -> fingers.pointerUp(id, event.eventTime)
                    else -> ignoredFingers.remove(id)
                }
                if (event.actionMasked == MotionEvent.ACTION_UP) ignoredFingers.clear()
            }
            MotionEvent.ACTION_CANCEL -> {
                cancelGesture()
                fingers.abort()
                ignoredFingers.clear()
            }
        }
        return true
    }

    override fun dispatchHoverEvent(event: MotionEvent): Boolean {
        logButtons("hover", event)
        if (isPen(event, 0)) {
            lastPenHoverMs = SystemClock.uptimeMillis()
            when (event.actionMasked) {
                MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
                    penHovering = true
                    cursorX = event.x; cursorY = event.y
                }
                MotionEvent.ACTION_HOVER_EXIT -> {
                    penHovering = false
                    cursorX = Float.NaN
                }
            }
            if (showsEraserCursor(event)) overlay.invalidate()
        }
        return true
    }

    /** Diagnostics for the pen's side buttons; read with `adb logcat -s InkNotes`. */
    private fun logButtons(source: String, event: MotionEvent) {
        if (event.buttonState != lastButtonState) {
            Log.i(TAG, "$source ${MotionEvent.actionToString(event.action)} buttons=${event.buttonState} (was $lastButtonState) tool=${event.getToolType(0)}")
            lastButtonState = event.buttonState
        }
    }

    private fun showsEraserCursor(event: MotionEvent) =
        tool == Tool.ERASER || event.getToolType(0) == MotionEvent.TOOL_TYPE_ERASER ||
            event.buttonState and ERASE_BUTTON != 0 || mode == Mode.ERASE

    private fun isPen(event: MotionEvent, index: Int): Boolean {
        val t = event.getToolType(index)
        return t == MotionEvent.TOOL_TYPE_STYLUS || t == MotionEvent.TOOL_TYPE_ERASER
    }

    /** Mode forced by the pen hardware (eraser end or a side button), or null. */
    private fun buttonMode(event: MotionEvent, index: Int): Mode? = when {
        event.getToolType(index) == MotionEvent.TOOL_TYPE_ERASER -> Mode.ERASE
        event.buttonState and ERASE_BUTTON != 0 -> Mode.ERASE
        event.buttonState and LASSO_BUTTON != 0 -> Mode.LASSO
        else -> null
    }

    private fun beginGesture(event: MotionEvent, index: Int) {
        requestUnbufferedDispatch(event)
        activePointerId = event.getPointerId(index)
        gestureStartTime = event.eventTime
        startViewX = event.getX(index); startViewY = event.getY(index)
        lastPenX = startViewX; lastPenY = startViewY
        pathLengthPx = 0f
        pressureSum = 0f; pressureCount = 0
        recordPressure(event.getPressure(index))

        val selectedImg = selectedImage
        val shape = shapeEdit()
        reshapeEdit = shape
        reshapeHandle = shape?.let { shapeHandleAt(startViewX, startViewY, it) } ?: -1
        val handle: Handle
        val target: HandleTarget
        when {
            shape != null -> { handle = Handle.NONE; target = HandleTarget.STROKES }
            selection.isNotEmpty() -> { handle = handleAt(startViewX, startViewY); target = HandleTarget.STROKES }
            selectedImg != null -> { handle = imageHandleAt(startViewX, startViewY, selectedImg); target = HandleTarget.IMAGE }
            else -> { handle = Handle.NONE; target = HandleTarget.NONE }
        }
        val hitImage = if (tool == Tool.SELECT && handle == Handle.NONE && !(selection.isNotEmpty() && selectionHit(startViewX, startViewY))) {
            imageAt(viewport.toDocX(startViewX), viewport.toDocY(startViewY))
        } else null
        val newMode = buttonMode(event, index) ?: when {
            tool == Tool.ERASER -> Mode.ERASE
            reshapeHandle >= 0 -> Mode.RESHAPE
            handle == Handle.ROTATE -> Mode.ROTATE
            handle != Handle.NONE -> Mode.RESIZE
            selection.isNotEmpty() && selectionHit(startViewX, startViewY) -> Mode.MOVE
            hitImage != null -> Mode.IMAGE_DRAG
            tool == Tool.SELECT -> Mode.LASSO
            tool == Tool.LINE -> Mode.LINE
            tool == Tool.SHAPE -> Mode.SHAPE
            tool == Tool.SNIP -> Mode.SNIP
            else -> Mode.INK
        }
        grabbedHandle = handle
        handleTarget = if (handle != Handle.NONE) target else HandleTarget.NONE
        draggedImage = hitImage
        startMode(newMode, event)
    }

    private fun startMode(newMode: Mode, event: MotionEvent?) {
        if (newMode != Mode.MOVE && newMode != Mode.RESIZE && newMode != Mode.ROTATE && newMode != Mode.RESHAPE) clearSelection()
        if (newMode != Mode.IMAGE_DRAG && newMode != Mode.RESIZE && newMode != Mode.ROTATE) clearImageSelection()
        mode = newMode
        when (newMode) {
            Mode.ERASE -> {
                erasedInGesture.clear()
                lastEraseX = startViewX; lastEraseY = startViewY
                eraseAt(startViewX, startViewY, startViewX, startViewY)
            }
            Mode.LASSO -> {
                lasso.clear()
                lasso.add(viewport.toDocX(startViewX), viewport.toDocY(startViewY))
                overlay.invalidate()
            }
            Mode.MOVE -> {
                dragging = false
                dragDx = 0f; dragDy = 0f
            }
            Mode.IMAGE_DRAG -> {
                selectedImage = draggedImage
                onImageSelected?.invoke(true)
                dragging = false
                dragDx = 0f; dragDy = 0f
            }
            Mode.RESIZE -> {
                val (ax, ay) = if (handleTarget == HandleTarget.IMAGE) {
                    imageAnchorFor(grabbedHandle, selectedImage ?: return)
                } else {
                    anchorFor(grabbedHandle, selectionBounds(selectionRect) ?: return)
                }
                resizeAnchorX = ax; resizeAnchorY = ay
                val sx = viewport.toDocX(startViewX); val sy = viewport.toDocY(startViewY)
                resizeInitialDist = hypot(sx - ax, sy - ay).coerceAtLeast(MIN_HANDLE_DIST)
                resizeFactor = 1f
                bands.markDirty(selection)
                committed.invalidate()
            }
            Mode.ROTATE -> {
                if (handleTarget == HandleTarget.IMAGE) {
                    val img = selectedImage ?: return
                    rotateCenterX = img.centerX; rotateCenterY = img.centerY
                } else {
                    val r = selectionBounds(selectionRect) ?: return
                    rotateCenterX = (r.left + r.right) / 2f; rotateCenterY = (r.top + r.bottom) / 2f
                }
                val sx = viewport.toDocX(startViewX); val sy = viewport.toDocY(startViewY)
                rotateInitialAngle = atan2(sy - rotateCenterY, sx - rotateCenterX)
                rotateDelta = 0f
                bands.markDirty(selection)
                committed.invalidate()
            }
            Mode.LINE -> {
                event?.let { predictor.record(it) }
                activeBrush = newBrush()
                lineStartX = viewport.toDocX(startViewX); lineStartY = viewport.toDocY(startViewY)
                updateLine(lastPenX, lastPenY)
            }
            Mode.SHAPE -> {
                event?.let { predictor.record(it) }
                activeBrush = newBrush()
                lineStartX = viewport.toDocX(startViewX); lineStartY = viewport.toDocY(startViewY)
                shapePreview = null
                axesPreviewLayout = null
            }
            Mode.RESHAPE -> {
                event?.let { predictor.record(it) }
                shapePreview = null
                previewHandles = null
                bands.markDirty(selection)
                committed.invalidate()
            }
            Mode.SNIP -> {
                val x = viewport.toDocX(startViewX); val y = viewport.toDocY(startViewY)
                snipRect.set(x, y, x, y)
            }
            Mode.INK -> {
                val brush = newBrush()
                activeBrush = brush
                lineStartX = viewport.toDocX(startViewX); lineStartY = viewport.toDocY(startViewY)
                predictor.record(event!!)
                attachInProgress() // the pen came down before the post-resume frame committed
                activeStrokeId = inProgress.startStroke(event, activePointerId, brush, viewToDoc)
                if (holdToStraighten) restartHoldTimer(startViewX, startViewY)
            }
            Mode.NONE -> Unit
        }
    }

    /** The fixed point a resize keeps in place: the corner opposite the one grabbed. */
    private fun anchorFor(handle: Handle, r: RectF): Pair<Float, Float> = when (handle) {
        Handle.TOP_LEFT -> r.right to r.bottom
        Handle.TOP_RIGHT -> r.left to r.bottom
        Handle.BOTTOM_LEFT -> r.right to r.top
        Handle.BOTTOM_RIGHT -> r.left to r.top
        else -> (r.left + r.right) / 2f to (r.top + r.bottom) / 2f
    }

    private fun newBrush() =
        Brush.createWithColorIntArgb(brushFamily, penColor, penSize, BRUSH_EPSILON_PX / viewport.scale)

    private fun continueGesture(event: MotionEvent) {
        val index = event.findPointerIndex(activePointerId)
        if (index < 0) return
        val x = event.getX(index)
        val y = event.getY(index)

        // A side button reported late switches a fresh ink/line gesture to erase or lasso.
        if ((mode == Mode.INK || mode == Mode.LINE || mode == Mode.SHAPE) && event.eventTime - gestureStartTime < LATE_BUTTON_MS) {
            buttonMode(event, index)?.let { late ->
                Log.i(TAG, "late button: switching $mode -> $late after ${event.eventTime - gestureStartTime} ms")
                abandonDrawing()
                startMode(late, null)
            }
        }

        when (mode) {
            Mode.ERASE -> {
                for (h in 0 until event.historySize) {
                    eraseStep(event.getHistoricalX(index, h), event.getHistoricalY(index, h))
                }
                eraseStep(x, y)
            }
            Mode.LASSO -> {
                for (h in 0 until event.historySize) lassoStep(event.getHistoricalX(index, h), event.getHistoricalY(index, h))
                lassoStep(x, y)
            }
            Mode.MOVE -> {
                if (!dragging) {
                    dragging = true
                    bands.markDirty(selection)
                    committed.invalidate() // hides the selection there; the overlay draws it moving
                }
                dragDx = (x - startViewX) / viewport.scale
                dragDy = (y - startViewY) / viewport.scale
                overlay.invalidate()
            }
            Mode.IMAGE_DRAG -> {
                if (!dragging) {
                    dragging = true
                    committed.invalidate() // hides the image there; the overlay draws it moving
                }
                dragDx = (x - startViewX) / viewport.scale
                dragDy = (y - startViewY) / viewport.scale
                overlay.invalidate()
            }
            Mode.RESIZE -> {
                val dx = viewport.toDocX(x); val dy = viewport.toDocY(y)
                val dist = hypot(dx - resizeAnchorX, dy - resizeAnchorY).coerceAtLeast(MIN_HANDLE_DIST)
                resizeFactor = (dist / resizeInitialDist).coerceIn(MIN_SCALE_FACTOR, MAX_SCALE_FACTOR)
                overlay.invalidate()
            }
            Mode.ROTATE -> {
                val dx = viewport.toDocX(x); val dy = viewport.toDocY(y)
                rotateDelta = atan2(dy - rotateCenterY, dx - rotateCenterX) - rotateInitialAngle
                overlay.invalidate()
            }
            Mode.LINE, Mode.SHAPE -> {
                trackPen(event, index, x, y)
                queuePreview(event, x, y)
            }
            Mode.SNIP -> {
                val x0 = viewport.toDocX(startViewX); val y0 = viewport.toDocY(startViewY)
                val x1 = viewport.toDocX(x); val y1 = viewport.toDocY(y)
                snipRect.set(minOf(x0, x1), minOf(y0, y1), maxOf(x0, x1), maxOf(y0, y1))
                overlay.invalidate()
            }
            Mode.RESHAPE -> {
                lastPenX = x; lastPenY = y
                queuePreview(event, x, y)
            }
            Mode.INK -> {
                trackPen(event, index, x, y)
                val id = activeStrokeId ?: return
                predictor.record(event)
                val predicted = if (usePrediction) predictor.predict() else null
                try {
                    inProgress.addToStroke(event, activePointerId, id, predicted)
                } finally {
                    predicted?.recycle()
                }
                if (holdToStraighten && hypot(x - holdAnchorX, y - holdAnchorY) > HOLD_TOLERANCE_PX) {
                    restartHoldTimer(x, y)
                }
            }
            Mode.NONE -> Unit
        }
    }

    /** Notes where the line or shape preview should reach; it is rebuilt when the next frame is drawn. */
    private fun queuePreview(event: MotionEvent, x: Float, y: Float) {
        previewX = x; previewY = y
        predictor.record(event)
        if (usePrediction) predictor.predict()?.let { p ->
            val i = p.findPointerIndex(activePointerId)
            if (i >= 0) { previewX = p.getX(i); previewY = p.getY(i) }
            p.recycle()
        }
        if (!previewPending) {
            previewPending = true
            overlay.invalidate()
        }
    }

    /** Builds the queued preview (called while drawing a frame, so it must not invalidate). */
    private fun buildPreview(viewX: Float, viewY: Float) {
        previewPending = false
        when (mode) {
            Mode.LINE -> buildLine(viewX, viewY)
            Mode.SHAPE -> buildShape(viewX, viewY)
            Mode.RESHAPE -> {
                val edit = reshapeEdit ?: return
                val r = edit.reshape(reshapeHandle, viewport.toDocX(viewX), viewport.toDocY(viewY))
                shapePreview = r.outlines
                previewHandles = r.handles
                if (edit is Shapes.LineEdit) lineAngle = edit.angle
            }
            else -> Unit
        }
    }

    private fun trackPen(event: MotionEvent, index: Int, x: Float, y: Float) {
        pathLengthPx += hypot(x - lastPenX, y - lastPenY)
        lastPenX = x; lastPenY = y
        recordPressure(event.getPressure(index))
    }

    private fun endGesture(event: MotionEvent) {
        removeCallbacks(holdRunnable)
        // The preview may show a predicted or not yet drawn position: commit the real one.
        if (mode == Mode.LINE || mode == Mode.SHAPE || (mode == Mode.RESHAPE && shapePreview != null)) buildPreview(lastPenX, lastPenY)
        when (mode) {
            Mode.ERASE -> {
                if (erasedInGesture.isNotEmpty()) history.remove(erasedInGesture.toList())
                erasedInGesture.clear()
            }
            Mode.LASSO -> finishLasso()
            Mode.MOVE -> finishMove()
            Mode.IMAGE_DRAG -> finishImageDrag()
            Mode.RESIZE -> finishResize()
            Mode.ROTATE -> finishRotate()
            Mode.LINE -> linePreview?.let { history.add(listOf(it)) }
            Mode.SHAPE -> shapePreview?.let { history.add(Shapes.strokes(it)) }
            Mode.RESHAPE -> finishReshape()
            Mode.SNIP -> if (snipRect.width() * viewport.scale >= MIN_SNIP_PX && snipRect.height() * viewport.scale >= MIN_SNIP_PX) {
                onSnip?.invoke(RectF(snipRect))
            }
            Mode.INK -> activeStrokeId?.let { inProgress.finishStroke(event, activePointerId, it) }
            Mode.NONE -> Unit
        }
        resetGesture()
    }

    private fun cancelGesture() {
        removeCallbacks(holdRunnable)
        if (activePointerId == INVALID) return
        when (mode) {
            Mode.ERASE -> { bands.markDirty(erasedInGesture); erasedInGesture.clear(); committed.invalidate() }
            Mode.INK, Mode.LINE, Mode.SHAPE -> abandonDrawing()
            else -> Unit
        }
        resetGesture()
    }

    /** Drops an in-progress ink stroke or line preview. */
    private fun abandonDrawing() {
        removeCallbacks(holdRunnable)
        activeStrokeId?.let { inProgress.cancelStroke(it) }
        activeStrokeId = null
        linePreview = null
        shapePreview = null
    }

    private fun resetGesture() {
        val wasTransforming = transformingSelection
        val wasTransformingImage = transformingImage
        mode = Mode.NONE
        activePointerId = INVALID
        activeStrokeId = null
        activeBrush = null
        linePreview = null
        shapePreview = null
        previewHandles = null
        previewPending = false
        axesPreviewLayout = null
        reshapeEdit = null
        reshapeHandle = -1
        lasso.clear()
        dragging = false
        dragDx = 0f; dragDy = 0f
        resizeFactor = 1f
        rotateDelta = 0f
        grabbedHandle = Handle.NONE
        handleTarget = HandleTarget.NONE
        draggedImage = null
        if (wasTransforming) {
            bands.markDirty(selection)
            committed.invalidate()
        }
        if (wasTransformingImage) committed.invalidate()
        overlay.invalidate()
    }

    private fun recordPressure(p: Float) {
        if (p > 0f) { pressureSum += p; pressureCount++ }
    }

    // ---------------------------------------------------------------- straight lines

    private fun restartHoldTimer(x: Float, y: Float) {
        holdAnchorX = x; holdAnchorY = y
        removeCallbacks(holdRunnable)
        postDelayed(holdRunnable, HOLD_TO_STRAIGHTEN_MS)
    }

    private fun onPenHeldStill() {
        if (mode != Mode.INK || pathLengthPx < MIN_LINE_LENGTH_PX) return
        // A line is drawn in a quick stroke; a pause at the end of a long hand-drawn shape is not a request to straighten it.
        if (SystemClock.uptimeMillis() - gestureStartTime - HOLD_TO_STRAIGHTEN_MS > STRAIGHTEN_MAX_DRAW_MS) return
        activeStrokeId?.let { inProgress.cancelStroke(it) }
        activeStrokeId = null
        mode = Mode.LINE
        performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        updateLine(lastPenX, lastPenY)
    }

    private fun updateLine(viewX: Float, viewY: Float) {
        buildLine(viewX, viewY)
        overlay.invalidate()
    }

    private fun buildLine(viewX: Float, viewY: Float) {
        val brush = activeBrush ?: return
        val pressure = if (pressureCount > 0) pressureSum / pressureCount else 0.5f
        lineAngle = LineAngle.measure(lineStartX, lineStartY, viewport.toDocX(viewX), viewport.toDocY(viewY))
        linePreview = StraightLine.build(brush, lineStartX, lineStartY, lineAngle.endX, lineAngle.endY, pressure)
    }

    // ---------------------------------------------------------------- shapes

    private fun buildShape(viewX: Float, viewY: Float) {
        val brush = activeBrush ?: return
        val pressure = if (pressureCount > 0) pressureSum / pressureCount else 0.5f
        val x0 = lineStartX; val y0 = lineStartY
        val x1 = viewport.toDocX(viewX); val y1 = viewport.toDocY(viewY)
        val dx = x1 - x0; val dy = y1 - y0
        val min = brush.size * 2
        shapePreview = if (abs(dx) < min && abs(dy) < min) null else when (shapeTool) {
            Shapes.Tool.RECT -> listOf(Shapes.rect(brush, minOf(x0, x1), minOf(y0, y1), maxOf(x0, x1), maxOf(y0, y1), pressure))
            Shapes.Tool.CIRCLE -> {
                // Dragged across its bounding square, from one corner.
                val d = maxOf(abs(dx), abs(dy))
                val sx = if (dx < 0) -1 else 1
                val sy = if (dy < 0) -1 else 1
                listOf(Shapes.circle(brush, x0 + sx * d / 2, y0 + sy * d / 2, d / 2, pressure))
            }
            Shapes.Tool.AXES -> {
                val layout = AxesLayout.create(x0, y0, x1, y1, plotStepMm * unitsPerMm)
                val current = shapePreview
                // Snapped to whole cells: most pen moves leave the plot as it is.
                if (layout == axesPreviewLayout && current != null) current else {
                    axesPreviewLayout = layout
                    val grid = Brush.createWithColorIntArgb(brushFamily, Shapes.GRID_COLOR, GRID_WIDTH_MM * unitsPerMm, BRUSH_EPSILON_PX / viewport.scale)
                    val arrow = maxOf(ARROW_MM * unitsPerMm, brush.size * 4)
                    Shapes.axes(brush, grid, layout, arrow, pressure)
                }
            }
        }
        if (shapePreview == null) axesPreviewLayout = null
    }

    /** The reshapable shape (or straight line) the selection is, cached while the selection stays the same. */
    private fun shapeEdit(): Shapes.Edit? {
        if (selection.isEmpty()) return null
        var key = selection.size.toLong()
        for (s in selection) key += System.identityHashCode(s).toLong() * 2654435761L
        if (key != shapeEditKey) {
            shapeEditKey = key
            shapeEditCache = Shapes.recognize(history.items.filter { it in selection })
        }
        return shapeEditCache
    }

    private fun shapeHandleAt(vx: Float, vy: Float, edit: Shapes.Edit): Int {
        val h = edit.handles
        var best = -1
        var bestDist = HANDLE_HIT_PX
        for (i in 0 until edit.handleCount) {
            val d = hypot(vx - viewport.toViewX(h[2 * i]), vy - viewport.toViewY(h[2 * i + 1]))
            if (d <= bestDist) { best = i; bestDist = d }
        }
        return best
    }

    private fun finishReshape() {
        val edit = reshapeEdit ?: return
        val result = Shapes.strokes(shapePreview ?: return)
        if (edit.source.size == 1 && result.size == 1) history.replace(mapOf(edit.source[0] to result[0]))
        else history.change(edit.source, result)
        selection.clear()
        selection.addAll(result)
        onSelectionChanged?.invoke(selection.size)
    }

    /** Selects the stroke under a tapped document point; a plot is selected whole. */
    private fun tapSelect(x: Float, y: Float) {
        val r = TAP_SELECT_PX / viewport.scale
        val box = ImmutableBox.fromTwoPoints(ImmutableVec(x - r, y - r), ImmutableVec(x + r, y + r))
        val hit = history.items.asReversed().firstOrNull { s ->
            val b = boundsOf(s)
            b != null && b.xMax >= x - r && b.xMin <= x + r && b.yMax >= y - r && b.yMin <= y + r &&
                s.shape.computeCoverageIsGreaterThan(box, 0f)
        } ?: return
        selection.add(hit)
        if (Shapes.kindOf(hit) in PLOT_KINDS) {
            // Grow over the plot's other strokes, which all touch its frame.
            val area = RectF()
            boundsOf(hit)?.let { area.set(it.xMin, it.yMin, it.xMax, it.yMax) }
            var grew = true
            while (grew) {
                grew = false
                for (s in history.items) {
                    if (s in selection) continue
                    val b = boundsOf(s) ?: continue
                    if (b.xMax < area.left || b.xMin > area.right || b.yMax < area.top || b.yMin > area.bottom) continue
                    if (Shapes.kindOf(s) !in PLOT_KINDS) continue
                    selection.add(s)
                    area.union(b.xMin, b.yMin, b.xMax, b.yMax)
                    grew = true
                }
            }
        }
        performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        onSelectionChanged?.invoke(selection.size)
    }

    // ---------------------------------------------------------------- eraser

    private fun eraseStep(x: Float, y: Float) {
        eraseAt(lastEraseX, lastEraseY, x, y)
        lastEraseX = x; lastEraseY = y
    }

    /** Erases strokes touched by the segment between two view points. */
    private fun eraseAt(vx0: Float, vy0: Float, vx1: Float, vy1: Float) {
        val x0 = viewport.toDocX(vx0); val y0 = viewport.toDocY(vy0)
        val x1 = viewport.toDocX(vx1); val y1 = viewport.toDocY(vy1)
        val r = eraserRadiusPx / viewport.scale
        val minX = minOf(x0, x1) - r
        val maxX = maxOf(x0, x1) + r
        val minY = minOf(y0, y1) - r
        val maxY = maxOf(y0, y1) + r
        val pointOnly = x0 == x1 && y0 == y1
        val box = if (pointOnly) ImmutableBox.fromTwoPoints(ImmutableVec(minX, minY), ImmutableVec(maxX, maxY)) else null
        val parallelogram = if (pointOnly) null else
            ImmutableParallelogram.fromSegmentAndPadding(
                ImmutableSegment(ImmutableVec(x0, y0), ImmutableVec(x1, y1)), r,
            )
        var hit = false
        for (stroke in history.items) {
            if (stroke in erasedInGesture) continue
            val b = boundsOf(stroke) ?: continue
            if (b.xMax < minX || b.xMin > maxX || b.yMax < minY || b.yMin > maxY) continue
            val touches = if (box != null) stroke.shape.computeCoverageIsGreaterThan(box, 0f)
            else stroke.shape.computeCoverageIsGreaterThan(parallelogram!!, 0f)
            if (touches) {
                erasedInGesture.add(stroke)
                bands.markDirty(listOf(stroke))
                hit = true
            }
        }
        cursorX = vx1; cursorY = vy1
        if (hit) committed.invalidate()
        overlay.invalidate()
    }

    // ---------------------------------------------------------------- lasso and selection

    private fun lassoStep(vx: Float, vy: Float) {
        if (hypot(vx - lastPenX, vy - lastPenY) < LASSO_MIN_STEP_PX) return
        lastPenX = vx; lastPenY = vy
        lasso.add(viewport.toDocX(vx), viewport.toDocY(vy))
        overlay.invalidate()
    }

    private fun finishLasso() {
        if (lasso.size < 3) {
            tapSelect(viewport.toDocX(startViewX), viewport.toDocY(startViewY))
            return
        }
        var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
        for (i in 0 until lasso.size) {
            minX = minOf(minX, lasso.x(i)); maxX = maxOf(maxX, lasso.x(i))
            minY = minOf(minY, lasso.y(i)); maxY = maxOf(maxY, lasso.y(i))
        }
        val input = StrokeInput()
        for (stroke in history.items) {
            val b = boundsOf(stroke) ?: continue
            if (b.xMax < minX || b.xMin > maxX || b.yMax < minY || b.yMin > maxY) continue
            val inputs = stroke.inputs
            val hit = lasso.selects(inputs.size) { i, out ->
                inputs.populate(i, input)
                out[0] = input.x; out[1] = input.y
            }
            if (hit) selection.add(stroke)
        }
        if (selection.isNotEmpty()) {
            performHapticFeedback(HapticFeedbackConstants.CONFIRM)
            onSelectionChanged?.invoke(selection.size)
        }
    }

    private fun finishMove() {
        if (dragDx == 0f && dragDy == 0f) return
        val dx = dragDx
        val dy = dragDy
        replaceSelection { StrokeOps.translate(it, dx, dy) }
    }

    private fun finishImageDrag() {
        val img = selectedImage ?: return
        if (dragDx == 0f && dragDy == 0f) return
        val moved = img.movedBy(dragDx, dragDy)
        // Set before replace(): its listener would otherwise see the old (now gone) selectedImage
        // and clear the selection (firing onImageSelected(false)) before this function can restore it.
        selectedImage = moved
        images.replace(mapOf(img to moved))
    }

    private fun finishResize() {
        if (kotlin.math.abs(resizeFactor - 1f) < 1e-4f) return
        val f = resizeFactor; val ax = resizeAnchorX; val ay = resizeAnchorY
        if (handleTarget == HandleTarget.IMAGE) {
            val img = selectedImage ?: return
            val scaled = img.scaledBy(f, ax, ay)
            // Set before replace(): see the comment in finishImageDrag().
            selectedImage = scaled
            images.replace(mapOf(img to scaled))
        } else {
            replaceSelection { StrokeOps.scale(it, f, ax, ay) }
        }
    }

    private fun finishRotate() {
        if (kotlin.math.abs(rotateDelta) < 1e-4f) return
        val d = rotateDelta; val cx = rotateCenterX; val cy = rotateCenterY
        if (handleTarget == HandleTarget.IMAGE) {
            val img = selectedImage ?: return
            val rotated = img.rotatedBy(d, cx, cy)
            selectedImage = rotated
            images.replace(mapOf(img to rotated))
        } else {
            replaceSelection { StrokeOps.rotate(it, d, cx, cy) }
        }
    }

    /** Selection bounds in document coordinates, or null without a selection. */
    private fun selectionBounds(out: RectF): RectF? {
        if (selection.isEmpty()) return null
        out.set(Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
        for (s in selection) {
            val b = boundsOf(s) ?: continue
            out.union(b.xMin, b.yMin, b.xMax, b.yMax)
        }
        return out
    }

    private val selectionRect = RectF()

    private fun selectionHit(vx: Float, vy: Float): Boolean {
        val r = selectionBounds(selectionRect) ?: return false
        val pad = SELECTION_PAD_PX / viewport.scale
        return viewport.toDocX(vx) in (r.left - pad)..(r.right + pad) &&
            viewport.toDocY(vy) in (r.top - pad)..(r.bottom + pad)
    }

    /** True while the selection is being moved, resized or rotated (hidden from the normal draw). */
    private val transformingSelection: Boolean
        get() = (mode == Mode.MOVE && dragging) || mode == Mode.RESHAPE || (mode == Mode.RESIZE || mode == Mode.ROTATE) && handleTarget == HandleTarget.STROKES

    /** True while the selected image is being dragged, resized or rotated (hidden from the normal draw). */
    private val transformingImage: Boolean
        get() = (mode == Mode.IMAGE_DRAG && dragging) || (mode == Mode.RESIZE || mode == Mode.ROTATE) && handleTarget == HandleTarget.IMAGE

    /** The corner or rotate handle at this view point, or [Handle.NONE]. */
    private fun handleAt(vx: Float, vy: Float): Handle {
        val r = selectionBounds(selectionRect) ?: return Handle.NONE
        val tol = HANDLE_HIT_PX
        val corners = listOf(
            Handle.TOP_LEFT to (r.left to r.top), Handle.TOP_RIGHT to (r.right to r.top),
            Handle.BOTTOM_LEFT to (r.left to r.bottom), Handle.BOTTOM_RIGHT to (r.right to r.bottom),
        )
        for ((h, p) in corners) {
            val sx = viewport.toViewX(p.first); val sy = viewport.toViewY(p.second)
            if (hypot(vx - sx, vy - sy) <= tol) return h
        }
        val midX = viewport.toViewX((r.left + r.right) / 2f)
        val topY = viewport.toViewY(r.top) - ROTATE_HANDLE_OFFSET_PX
        if (hypot(vx - midX, vy - topY) <= tol) return Handle.ROTATE
        return Handle.NONE
    }

    /**
     * The live, doc-space-only transform of the active selection gesture (identity when none is
     * active). Composed with [docToView] to preview strokes, or applied to the original selection
     * bounds corners to draw the handles at their current position.
     */
    private fun currentSelectionTransform(): Matrix {
        docSpaceTransform.reset()
        when (mode) {
            Mode.MOVE, Mode.IMAGE_DRAG -> if (dragging) docSpaceTransform.postTranslate(dragDx, dragDy)
            Mode.RESIZE -> {
                docSpaceTransform.postTranslate(-resizeAnchorX, -resizeAnchorY)
                docSpaceTransform.postScale(resizeFactor, resizeFactor)
                docSpaceTransform.postTranslate(resizeAnchorX, resizeAnchorY)
            }
            Mode.ROTATE -> docSpaceTransform.postRotate(Math.toDegrees(rotateDelta.toDouble()).toFloat(), rotateCenterX, rotateCenterY)
            else -> Unit
        }
        return docSpaceTransform
    }

    /** Ink widths by (brush size, pressure); see [inkWidth]. */
    private val inkWidths = HashMap<Pair<Float, Float>, Float>()

    /**
     * How wide the pen brush of [brush]'s size draws at [pressure] (document units), measured
     * on a short straight stroke, so a previewed outline matches the ink it becomes.
     */
    private fun inkWidth(brush: Brush, pressure: Float): Float = inkWidths.getOrPut(brush.size to pressure) {
        if (inkWidths.size > 32) inkWidths.clear()
        val box = StraightLine.build(brush, 0f, 0f, brush.size * 20, 0f, pressure).shape.computeBoundingBox()
        box?.let { it.yMax - it.yMin } ?: brush.size
    }

    private fun boundsOf(stroke: Stroke): Box? =
        boundsCache.getOrPut(stroke) { stroke.shape.computeBoundingBox() ?: return null }

    // ---------------------------------------------------------------- rendering

    /** Background and committed strokes. Invalidated only when they change. */
    private inner class CommittedLayer(context: Context) : View(context) {
        override fun onDraw(canvas: Canvas) {
            canvasBackground?.draw(canvas, viewport, width.toFloat(), height.toFloat())
                ?: backgroundRenderer.draw(canvas, viewport, pageBackground, unitsPerMm, width.toFloat(), height.toFloat())
            // Only strokes in view: a long notebook has thousands on other pages.
            val left = viewport.toDocX(0f); val right = viewport.toDocX(width.toFloat())
            val top = viewport.toDocY(0f); val bottom = viewport.toDocY(height.toFloat())
            // Images sit under the ink, so strokes can annotate over them.
            if (images.items.isNotEmpty()) drawImages(canvas, left, top, right, bottom)
            if (canvas.isHardwareAccelerated) {
                val settled = SystemClock.uptimeMillis() - lastViewportChangeMs >= TILE_SETTLE_MS
                val stale = bands.draw(canvas, docToView, viewport.scale, viewport.fitScale * MAX_TILE_ZOOM, settled, left, top, right, bottom)
                // Tiles shown scaled while zooming: redraw them sharp once the view is still.
                if (stale) postInvalidateDelayed(TILE_SETTLE_MS)
                return
            }
            canvas.save()
            canvas.concat(docToView)
            for (stroke in history.items) {
                val b = boundsOf(stroke) ?: continue
                if (b.xMax < left || b.xMin > right || b.yMax < top || b.yMin > bottom) continue
                if (stroke in erasedInGesture) continue
                if (transformingSelection && stroke in selection) continue
                renderer.draw(canvas, stroke, docToView)
            }
            canvas.restore()
        }

        private fun drawImages(canvas: Canvas, left: Float, top: Float, right: Float, bottom: Float) {
            val hideSelected = transformingImage
            canvas.save()
            canvas.concat(docToView)
            for (img in images.items) {
                if (hideSelected && img === selectedImage) continue
                if (!imageIntersects(img, left, top, right, bottom)) continue
                if (img.rotation == 0f) {
                    imageDst.set(img.x, img.y, img.x + img.width, img.y + img.height)
                    canvas.drawBitmap(img.bitmap, null, imageDst, imagePaint)
                } else {
                    drawRotatedImage(canvas, img)
                }
            }
            canvas.restore()
        }

        /** Draws [img] rotated about its own centre; [canvas] is already in document space. */
        private fun drawRotatedImage(canvas: Canvas, img: PlacedImage) {
            canvas.save()
            canvas.translate(img.centerX, img.centerY)
            canvas.rotate(Math.toDegrees(img.rotation.toDouble()).toFloat())
            imageDst.set(-img.width / 2f, -img.height / 2f, img.width / 2f, img.height / 2f)
            canvas.drawBitmap(img.bitmap, null, imageDst, imagePaint)
            canvas.restore()
        }
    }

    /** Transient feedback, redrawn on every pen move without touching the committed strokes. */
    private inner class OverlayLayer(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
            color = Color.GRAY
        }
        private val lassoPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
            color = SELECTION_COLOR
            pathEffect = DashPathEffect(floatArrayOf(10f, 8f), 0f)
        }
        private val lassoFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = SELECTION_COLOR and 0x00FFFFFF or 0x14000000
        }
        private val labelText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 14f * density
            isFakeBoldText = true
        }
        private val labelBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCC333333.toInt() }
        private val labelBgSnapped = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE01E88E5.toInt() }
        private val handleFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Color.WHITE }
        private val handleStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
            color = SELECTION_COLOR
        }
        private val lassoPath = Path()
        private val selectionPath = Path()
        private val viewRect = RectF()
        private val cornerPoints = FloatArray(10) // 4 box corners + the rotate handle, doc space then view space

        override fun onDraw(canvas: Canvas) {
            if (previewPending) buildPreview(previewX, previewY)
            val resizingOrRotatingStrokes = (mode == Mode.RESIZE || mode == Mode.ROTATE) && handleTarget == HandleTarget.STROKES
            val resizingOrRotatingImage = (mode == Mode.RESIZE || mode == Mode.ROTATE) && handleTarget == HandleTarget.IMAGE
            val movingStrokes = mode == Mode.MOVE && dragging
            val draggingImage = mode == Mode.IMAGE_DRAG && dragging
            val shapes = shapePreview
            if (movingStrokes || resizingOrRotatingStrokes || resizingOrRotatingImage || draggingImage || linePreview != null || shapes != null) {
                canvas.save()
                canvas.concat(docToView)
                when {
                    movingStrokes -> {
                        canvas.translate(dragDx, dragDy)
                        scratchMatrix.set(docToView)
                        scratchMatrix.preTranslate(dragDx, dragDy)
                        for (stroke in history.items) {
                            if (stroke in selection) renderer.draw(canvas, stroke, scratchMatrix)
                        }
                    }
                    draggingImage -> selectedImage?.let { img ->
                        imageDst.set(img.x + dragDx, img.y + dragDy, img.x + img.width + dragDx, img.y + img.height + dragDy)
                        canvas.drawBitmap(img.bitmap, null, imageDst, imagePaint)
                    }
                    resizingOrRotatingImage -> selectedImage?.let { drawTransformingImage(canvas, it) }
                    resizingOrRotatingStrokes -> {
                        scratchMatrix.set(docToView)
                        scratchMatrix.preConcat(currentSelectionTransform())
                        for (stroke in history.items) {
                            if (stroke in selection) renderer.draw(canvas, stroke, scratchMatrix)
                        }
                    }
                    shapes != null -> for (o in shapes) drawOutline(canvas, o)
                    else -> linePreview?.let { renderer.draw(canvas, it, docToView) }
                }
                canvas.restore()
            }
            if (linePreview != null || (mode == Mode.RESHAPE && reshapeEdit is Shapes.LineEdit && shapes != null)) drawAngleLabel(canvas)
            if (mode == Mode.RESHAPE) previewHandles?.let { drawShapeHandles(canvas, it, reshapeEdit is Shapes.AxesEdit) }

            if (mode == Mode.SNIP) {
                viewRect.set(viewport.toViewX(snipRect.left), viewport.toViewY(snipRect.top), viewport.toViewX(snipRect.right), viewport.toViewY(snipRect.bottom))
                canvas.drawRect(viewRect, lassoFill)
                canvas.drawRect(viewRect, lassoPaint)
            }
            if (mode == Mode.LASSO && lasso.size > 1) {
                lassoPath.rewind()
                lassoPath.moveTo(viewport.toViewX(lasso.x(0)), viewport.toViewY(lasso.y(0)))
                for (i in 1 until lasso.size) lassoPath.lineTo(viewport.toViewX(lasso.x(i)), viewport.toViewY(lasso.y(i)))
                canvas.drawPath(lassoPath, lassoFill)
                canvas.drawPath(lassoPath, lassoPaint)
            }
            drawSelection(canvas)
            drawImageSelection(canvas)
            if (!cursorX.isNaN() && (mode == Mode.ERASE || tool == Tool.ERASER)) {
                canvas.drawCircle(cursorX, cursorY, eraserRadiusPx, cursorPaint)
            }
        }

        private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val outlinePath = Path()

        /** A shape outline as the plain line its ink stroke will be; [canvas] is in document space. */
        private fun drawOutline(canvas: Canvas, o: Shapes.Outline) {
            val xy = o.xy
            outlinePath.rewind()
            outlinePath.moveTo(xy[0], xy[1])
            for (i in 1 until xy.size / 2) outlinePath.lineTo(xy[2 * i], xy[2 * i + 1])
            outlinePaint.color = o.brush.colorIntArgb
            outlinePaint.strokeWidth = inkWidth(o.brush, o.pressure)
            canvas.drawPath(outlinePath, outlinePaint)
        }

        /** [img] scaled/rotated/moved by the live gesture, while the committed layer hides the original. */
        private fun drawTransformingImage(canvas: Canvas, img: PlacedImage) {
            scratchMatrix.reset()
            scratchMatrix.postTranslate(-img.width / 2f, -img.height / 2f)
            scratchMatrix.postRotate(Math.toDegrees(img.rotation.toDouble()).toFloat())
            scratchMatrix.postTranslate(img.centerX, img.centerY)
            scratchMatrix.postConcat(currentSelectionTransform())
            canvas.save()
            canvas.concat(scratchMatrix)
            // scratchMatrix maps the (0,0)-(width,height) doc-space box, not the bitmap's own pixel
            // size, onto the canvas — draw into that box instead of at native pixel size.
            imageDst.set(0f, 0f, img.width, img.height)
            canvas.drawBitmap(img.bitmap, null, imageDst, imagePaint)
            canvas.restore()
        }

        /** A dashed outline with handles around the selected image, at its current (live) position. */
        private fun drawImageSelection(canvas: Canvas) {
            val img = selectedImage ?: return
            val padDoc = SELECTION_PAD_PX / viewport.scale
            val handleOffsetDoc = ROTATE_HANDLE_OFFSET_PX / viewport.scale
            val hw = img.width / 2f + padDoc; val hh = img.height / 2f + padDoc
            val c = cos(img.rotation); val s = sin(img.rotation)
            val cx = img.centerX; val cy = img.centerY
            fun place(lx: Float, ly: Float) = (cx + lx * c - ly * s) to (cy + lx * s + ly * c)
            val tl = place(-hw, -hh); val tr = place(hw, -hh); val br = place(hw, hh); val bl = place(-hw, hh)
            val rot = place(0f, -hh - handleOffsetDoc)
            cornerPoints[0] = tl.first; cornerPoints[1] = tl.second
            cornerPoints[2] = tr.first; cornerPoints[3] = tr.second
            cornerPoints[4] = br.first; cornerPoints[5] = br.second
            cornerPoints[6] = bl.first; cornerPoints[7] = bl.second
            cornerPoints[8] = rot.first; cornerPoints[9] = rot.second
            currentSelectionTransform().mapPoints(cornerPoints)
            fun vx(i: Int) = viewport.toViewX(cornerPoints[2 * i])
            fun vy(i: Int) = viewport.toViewY(cornerPoints[2 * i + 1])

            selectionPath.rewind()
            selectionPath.moveTo(vx(0), vy(0))
            selectionPath.lineTo(vx(1), vy(1)); selectionPath.lineTo(vx(2), vy(2)); selectionPath.lineTo(vx(3), vy(3))
            selectionPath.close()
            canvas.drawPath(selectionPath, lassoPaint)

            canvas.drawLine((vx(0) + vx(1)) / 2f, (vy(0) + vy(1)) / 2f, vx(4), vy(4), handleStroke)
            val hs = HANDLE_SIZE_PX
            for (i in 0 until 4) {
                viewRect.set(vx(i) - hs, vy(i) - hs, vx(i) + hs, vy(i) + hs)
                canvas.drawRect(viewRect, handleFill)
                canvas.drawRect(viewRect, handleStroke)
            }
            canvas.drawCircle(vx(4), vy(4), hs, handleFill)
            canvas.drawCircle(vx(4), vy(4), hs, handleStroke)
        }

        /** The selection's (possibly moved/scaled/rotated) outline, and its drag/resize/rotate handles. */
        private fun drawSelection(canvas: Canvas) {
            if (mode == Mode.RESHAPE) return
            val r = selectionBounds(selectionRect) ?: return
            shapeEdit()?.let { edit ->
                if (mode == Mode.MOVE && dragging) return@let
                val pad = SELECTION_PAD_PX
                viewRect.set(viewport.toViewX(r.left) - pad, viewport.toViewY(r.top) - pad, viewport.toViewX(r.right) + pad, viewport.toViewY(r.bottom) + pad)
                canvas.drawRect(viewRect, lassoFill)
                canvas.drawRect(viewRect, lassoPaint)
                drawShapeHandles(canvas, edit.handles, edit is Shapes.AxesEdit)
                return
            }
            val padDoc = SELECTION_PAD_PX / viewport.scale
            val handleOffsetDoc = ROTATE_HANDLE_OFFSET_PX / viewport.scale
            val midX = (r.left + r.right) / 2f
            cornerPoints[0] = r.left - padDoc; cornerPoints[1] = r.top - padDoc
            cornerPoints[2] = r.right + padDoc; cornerPoints[3] = r.top - padDoc
            cornerPoints[4] = r.right + padDoc; cornerPoints[5] = r.bottom + padDoc
            cornerPoints[6] = r.left - padDoc; cornerPoints[7] = r.bottom + padDoc
            cornerPoints[8] = midX; cornerPoints[9] = r.top - padDoc - handleOffsetDoc
            currentSelectionTransform().mapPoints(cornerPoints)
            fun vx(i: Int) = viewport.toViewX(cornerPoints[2 * i])
            fun vy(i: Int) = viewport.toViewY(cornerPoints[2 * i + 1])

            selectionPath.rewind()
            selectionPath.moveTo(vx(0), vy(0))
            selectionPath.lineTo(vx(1), vy(1)); selectionPath.lineTo(vx(2), vy(2)); selectionPath.lineTo(vx(3), vy(3))
            selectionPath.close()
            canvas.drawPath(selectionPath, lassoFill)
            canvas.drawPath(selectionPath, lassoPaint)

            // Resize is pen-only (see beginGesture); hide the handles on a read-only or locked view is not needed here.
            canvas.drawLine((vx(0) + vx(1)) / 2f, (vy(0) + vy(1)) / 2f, vx(4), vy(4), handleStroke)
            val hs = HANDLE_SIZE_PX
            for (i in 0 until 4) {
                viewRect.set(vx(i) - hs, vy(i) - hs, vx(i) + hs, vy(i) + hs)
                canvas.drawRect(viewRect, handleFill)
                canvas.drawRect(viewRect, handleStroke)
            }
            canvas.drawCircle(vx(4), vy(4), hs, handleFill)
            canvas.drawCircle(vx(4), vy(4), hs, handleStroke)
        }

        /** The reshape handles of a shape: squares at corners and line ends, a circle at a plot's origin. */
        private fun drawShapeHandles(canvas: Canvas, h: FloatArray, plot: Boolean) {
            val hs = HANDLE_SIZE_PX
            for (i in 0 until h.size / 2) {
                val x = viewport.toViewX(h[2 * i]); val y = viewport.toViewY(h[2 * i + 1])
                if (plot && i == 4) {
                    canvas.drawCircle(x, y, hs * 1.3f, handleFill)
                    canvas.drawCircle(x, y, hs * 1.3f, handleStroke)
                } else {
                    viewRect.set(x - hs, y - hs, x + hs, y + hs)
                    canvas.drawRect(viewRect, handleFill)
                    canvas.drawRect(viewRect, handleStroke)
                }
            }
        }

        /** Angle bubble above-right of the line's end point, kept inside the view. */
        private fun drawAngleLabel(canvas: Canvas) {
            val text = LineAngle.format(lineAngle.degrees)
            val pad = 6f * density
            val w = labelText.measureText(text) + 2 * pad
            val h = labelText.textSize + 2 * pad
            val ex = viewport.toViewX(lineAngle.endX)
            val ey = viewport.toViewY(lineAngle.endY)
            val left = (ex + LABEL_OFFSET_DP * density).coerceIn(0f, width - w)
            val top = (ey - LABEL_OFFSET_DP * density - h).coerceIn(0f, height - h)
            viewRect.set(left, top, left + w, top + h)
            canvas.drawRoundRect(viewRect, h / 2, h / 2, if (lineAngle.snapped) labelBgSnapped else labelBg)
            canvas.drawText(text, left + pad, top + pad - labelText.ascent() * 0.92f, labelText)
        }
    }

    companion object {
        private const val RECLAIM_DELAY_MS = 500L
        private val reclaimExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "ink-reclaim").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
        }

        /**
         * Jetpack Ink 1.0.0's front-buffered renderer abandons a full-screen graphics buffer (~8 MB
         * here) plus unclosed native handles per stroke, freed only when the GC finalizes them. With
         * a tiny Java heap the GC rarely runs, so they piled up to gigabytes and got the app killed.
         * Collecting shortly after writing pauses keeps that bounded.
         */
        private val reclaimNative = Runnable {
            reclaimExecutor.execute {
                Runtime.getRuntime().gc()
                System.runFinalization()
            }
        }

        /** Logical sketch page width in document units. */
        const val SKETCH_PAGE_WIDTH = 1000f

        /** Physical width the sketch page represents, for mm-based grid spacing (A4 width). */
        const val SKETCH_PAGE_WIDTH_MM = 210f

        /** Lower side button of the Lenovo Precision Pen 2 (verified on device). */
        const val ERASE_BUTTON = MotionEvent.BUTTON_STYLUS_PRIMARY

        /** Upper side button of the Lenovo Precision Pen 2 (verified on device). */
        const val LASSO_BUTTON = MotionEvent.BUTTON_STYLUS_SECONDARY

        private const val TAG = "InkNotes"
        private const val INVALID = -1
        private const val PEN_NEARBY_GRACE_MS = 300L
        private const val LATE_BUTTON_MS = 250L
        private const val BRUSH_EPSILON_PX = 0.1f
        /** Above this zoom (relative to fit width) strokes are drawn directly instead of via tiles. */
        private const val MAX_TILE_ZOOM = 2.5f
        private const val TILE_SETTLE_MS = 200L
        private const val HOLD_TO_STRAIGHTEN_MS = 400L
        /** Strokes drawn for longer than this before the pen holds still are never straightened. */
        private const val STRAIGHTEN_MAX_DRAW_MS = 1500L
        private const val HOLD_TOLERANCE_PX = 12f
        private const val MIN_LINE_LENGTH_PX = 40f
        private const val LASSO_MIN_STEP_PX = 3f
        private const val SELECTION_PAD_PX = 10f
        private const val HANDLE_HIT_PX = 28f
        private const val HANDLE_SIZE_PX = 9f
        private const val ROTATE_HANDLE_OFFSET_PX = 40f
        private const val MIN_HANDLE_DIST = 1f
        private const val MIN_SCALE_FACTOR = 0.1f
        private const val MAX_SCALE_FACTOR = 10f
        private const val COPY_OFFSET_PX = 24f
        private const val TAP_SELECT_PX = 10f
        private const val MIN_SNIP_PX = 24f
        private const val GRID_WIDTH_MM = 0.25f
        private const val ARROW_MM = 2.5f
        private val PLOT_KINDS = setOf(Shapes.Kind.AXIS_X, Shapes.Kind.AXIS_Y, Shapes.Kind.GRID)
        private const val LABEL_OFFSET_DP = 14f
        private const val SELECTION_COLOR = 0xFF1E88E5.toInt()

        private fun identitySet(): MutableSet<Stroke> = Collections.newSetFromMap(IdentityHashMap())
    }
}
