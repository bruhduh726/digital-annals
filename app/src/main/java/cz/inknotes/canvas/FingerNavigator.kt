package cz.inknotes.canvas

import android.view.MotionEvent
import kotlin.math.hypot

/**
 * Turns finger pointers into pan (1+ fingers), pinch zoom (2 fingers), double-tap and two-finger
 * double-tap.
 * Pointers are added explicitly, so the caller decides which fingers count (palm rejection).
 */
class FingerNavigator(private val touchSlop: Float, private val listener: Listener) {

    interface Listener {
        fun onPan(dx: Float, dy: Float)
        fun onZoom(factor: Float, focusX: Float, focusY: Float)
        fun onDoubleTap(x: Float, y: Float)
        /** A single finger tapped and lifted without panning (whether or not it becomes a double tap). */
        fun onTap(x: Float, y: Float) {}
        /**
         * Two fingers tapped together twice in quick succession without panning (the quick undo
         * gesture; a single two-finger tap happens too easily by accident).
         */
        fun onTwoFingerDoubleTap(x: Float, y: Float) {}
    }

    private class Pt(var x: Float, var y: Float)

    private val pointers = LinkedHashMap<Int, Pt>()
    private var refX = 0f
    private var refY = 0f
    private var refSpan = 0f

    private var downTime = 0L
    private var downX = 0f
    private var downY = 0f
    private var moved = false
    private var maxPointers = 0

    private var lastTapTime = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f

    // Tracks whether the centroid has drifted since a second finger joined, for two-finger-tap detection.
    private var twoDownTime = 0L
    private var twoDownX = 0f
    private var twoDownY = 0f
    private var twoMoved = false
    private var lastTwoTapTime = 0L
    private var lastTwoTapX = 0f
    private var lastTwoTapY = 0f

    val isActive: Boolean get() = pointers.isNotEmpty()

    fun tracks(pointerId: Int) = pointerId in pointers

    fun pointerDown(pointerId: Int, x: Float, y: Float, time: Long) {
        if (pointers.isEmpty()) {
            downTime = time; downX = x; downY = y
            moved = false; maxPointers = 0
        }
        pointers[pointerId] = Pt(x, y)
        maxPointers = maxOf(maxPointers, pointers.size)
        if (pointers.size == 2) {
            val (cx, cy, _) = centroidAndSpan()
            twoDownTime = time; twoDownX = cx; twoDownY = cy; twoMoved = false
        }
        resetReference()
    }

    fun move(event: MotionEvent) {
        if (pointers.isEmpty()) return
        for ((id, p) in pointers) {
            val i = event.findPointerIndex(id)
            if (i >= 0) { p.x = event.getX(i); p.y = event.getY(i) }
        }
        if (pointers.size >= 2 && !twoMoved) {
            val (cx, cy, _) = centroidAndSpan()
            if (hypot(cx - twoDownX, cy - twoDownY) >= touchSlop) twoMoved = true
        }
        if (!moved) {
            val first = pointers.values.first()
            if (pointers.size < 2 && hypot(first.x - downX, first.y - downY) < touchSlop) return
            moved = true
            resetReference()
            return
        }
        val (cx, cy, span) = centroidAndSpan()
        listener.onPan(cx - refX, cy - refY)
        if (pointers.size >= 2 && refSpan > 0f && span > 0f) listener.onZoom(span / refSpan, cx, cy)
        refX = cx; refY = cy; refSpan = span
    }

    fun pointerUp(pointerId: Int, time: Long) {
        if (pointers.remove(pointerId) == null) return
        if (pointers.isNotEmpty()) {
            resetReference()
            return
        }
        if (!moved && maxPointers == 1 && time - downTime < TAP_TIMEOUT_MS) {
            lastTwoTapTime = 0L
            val isDouble = time - lastTapTime < DOUBLE_TAP_TIMEOUT_MS &&
                hypot(downX - lastTapX, downY - lastTapY) < touchSlop * 4
            if (isDouble) {
                lastTapTime = 0L
                listener.onDoubleTap(downX, downY)
            } else {
                lastTapTime = time; lastTapX = downX; lastTapY = downY
            }
            listener.onTap(downX, downY)
        } else if (maxPointers == 2 && !twoMoved && time - twoDownTime < TAP_TIMEOUT_MS) {
            val isDouble = time - lastTwoTapTime < TWO_FINGER_DOUBLE_TAP_TIMEOUT_MS &&
                hypot(twoDownX - lastTwoTapX, twoDownY - lastTwoTapY) < touchSlop * 6
            if (isDouble) {
                lastTwoTapTime = 0L
                listener.onTwoFingerDoubleTap(twoDownX, twoDownY)
            } else {
                lastTwoTapTime = time; lastTwoTapX = twoDownX; lastTwoTapY = twoDownY
            }
        } else {
            lastTwoTapTime = 0L
        }
    }

    /** Drops all fingers, e.g. when the pen touches down. */
    fun abort() {
        pointers.clear()
        moved = true
        lastTapTime = 0L
        lastTwoTapTime = 0L
    }

    private fun resetReference() {
        val (cx, cy, span) = centroidAndSpan()
        refX = cx; refY = cy; refSpan = span
    }

    private fun centroidAndSpan(): Triple<Float, Float, Float> {
        val pts = pointers.values.take(2)
        if (pts.isEmpty()) return Triple(0f, 0f, 0f)
        if (pts.size == 1) return Triple(pts[0].x, pts[0].y, 0f)
        val (a, b) = pts
        return Triple((a.x + b.x) / 2f, (a.y + b.y) / 2f, hypot(a.x - b.x, a.y - b.y))
    }

    private companion object {
        const val TAP_TIMEOUT_MS = 250L
        const val DOUBLE_TAP_TIMEOUT_MS = 350L
        const val TWO_FINGER_DOUBLE_TAP_TIMEOUT_MS = 450L
    }
}
