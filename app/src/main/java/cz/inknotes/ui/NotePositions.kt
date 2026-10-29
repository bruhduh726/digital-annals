package cz.inknotes.ui

import android.content.Context
import cz.inknotes.canvas.InkCanvasView

/** Where each note was last viewed (the visible document rectangle), so reopening continues there. */
class NotePositions(context: Context) {
    class Position(val x: Float, val y: Float, val width: Float, val height: Float)

    private val prefs = context.getSharedPreferences("note_positions", Context.MODE_PRIVATE)

    fun load(path: String): Position? {
        val p = prefs.getString(path, null)?.split(',')?.mapNotNull { it.toFloatOrNull() } ?: return null
        if (p.size != 4 || p.any { !it.isFinite() } || p[2] <= 0f || p[3] <= 0f) return null
        return Position(p[0], p[1], p[2], p[3])
    }

    /** Remembers what [v] currently shows for the note at [path]. */
    fun save(path: String, v: InkCanvasView) {
        if (v.width == 0 || v.height == 0) return
        val vp = v.viewport
        prefs.edit().putString(path, "${vp.toDocX(0f)},${vp.toDocY(0f)},${v.width / vp.scale},${v.height / vp.scale}").apply()
    }
}
