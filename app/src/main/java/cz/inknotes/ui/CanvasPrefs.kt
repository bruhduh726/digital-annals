package cz.inknotes.ui

import android.content.Context
import cz.inknotes.canvas.BackgroundStyle
import cz.inknotes.canvas.PageBackground

/** Pen presets and canvas settings, persisted in app-private SharedPreferences (never in the vault). */
class CanvasPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("canvas", Context.MODE_PRIVATE)

    fun loadColors(): List<Int> =
        prefs.getString(KEY_COLORS, null)?.split(',')?.mapNotNull { it.toLongOrNull()?.toInt() }
            ?.takeIf { it.size == DEFAULT_COLORS.size } ?: DEFAULT_COLORS

    fun loadSizes(): List<Float> =
        prefs.getString(KEY_SIZES, null)?.split(',')?.mapNotNull { it.toFloatOrNull() }
            ?.takeIf { it.size == DEFAULT_SIZES.size } ?: DEFAULT_SIZES

    fun save(colors: List<Int>, sizes: List<Float>) {
        prefs.edit()
            .putString(KEY_COLORS, colors.joinToString(",") { (it.toLong() and 0xFFFFFFFFL).toString() })
            .putString(KEY_SIZES, sizes.joinToString(","))
            .apply()
    }

    var colorIndex: Int
        get() = prefs.getInt(KEY_COLOR_INDEX, 0)
        set(v) = prefs.edit().putInt(KEY_COLOR_INDEX, v).apply()

    var sizeIndex: Int
        get() = prefs.getInt(KEY_SIZE_INDEX, 1)
        set(v) = prefs.edit().putInt(KEY_SIZE_INDEX, v).apply()

    var usePrediction: Boolean
        get() = prefs.getBoolean(KEY_PREDICTION, true)
        set(v) = prefs.edit().putBoolean(KEY_PREDICTION, v).apply()

    var holdToStraighten: Boolean
        get() = prefs.getBoolean(KEY_HOLD_LINE, true)
        set(v) = prefs.edit().putBoolean(KEY_HOLD_LINE, v).apply()

    var locked: Boolean
        get() = prefs.getBoolean(KEY_LOCKED, false)
        set(v) = prefs.edit().putBoolean(KEY_LOCKED, v).apply()

    /** Eraser radius in view pixels (independent of zoom, like the pen cursor). */
    var eraserRadiusPx: Float
        get() = prefs.getFloat(KEY_ERASER_RADIUS, DEFAULT_ERASER_RADIUS_PX)
        set(v) = prefs.edit().putFloat(KEY_ERASER_RADIUS, v).apply()

    var background: PageBackground
        get() = PageBackground(
            style = runCatching { BackgroundStyle.valueOf(prefs.getString(KEY_BG_STYLE, null)!!) }
                .getOrDefault(BackgroundStyle.DOTS),
            spacingMm = prefs.getFloat(KEY_BG_SPACING, 5f),
        )
        set(v) = prefs.edit().putString(KEY_BG_STYLE, v.style.name).putFloat(KEY_BG_SPACING, v.spacingMm).apply()

    companion object {
        private const val KEY_COLORS = "colors"
        private const val KEY_SIZES = "sizes_doc_units"
        private const val KEY_COLOR_INDEX = "color_index"
        private const val KEY_SIZE_INDEX = "size_index"
        private const val KEY_PREDICTION = "prediction"
        private const val KEY_HOLD_LINE = "hold_to_straighten"
        private const val KEY_LOCKED = "locked"
        private const val KEY_BG_STYLE = "background_style"
        private const val KEY_BG_SPACING = "background_spacing_mm"
        private const val KEY_ERASER_RADIUS = "eraser_radius_px"
        const val DEFAULT_ERASER_RADIUS_PX = 14f
        const val MIN_ERASER_RADIUS_PX = 6f
        const val MAX_ERASER_RADIUS_PX = 60f

        val DEFAULT_COLORS = listOf(
            0xFF000000.toInt(), // black
            0xFF1E4FD8.toInt(), // blue
            0xFFD32F2F.toInt(), // red
            0xFF2E7D32.toInt(), // green
            0xFFF57C00.toInt(), // orange
            0xFF7B1FA2.toInt(), // purple
            0xFF757575.toInt(), // grey
            0xFF00838F.toInt(), // teal
        )

        /** Pen widths in document units (sketch page = 1000 units = 210 mm, so 1 unit ≈ 0.21 mm). */
        val DEFAULT_SIZES = listOf(1.5f, 2.5f, 4.5f)

        /** Picker palette for editing a color slot. */
        val PALETTE = listOf(
            0xFF000000, 0xFF424242, 0xFF757575, 0xFFBDBDBD,
            0xFF0D47A1, 0xFF1E4FD8, 0xFF2196F3, 0xFF00838F,
            0xFF1B5E20, 0xFF2E7D32, 0xFF43A047, 0xFF9E9D24,
            0xFFB71C1C, 0xFFD32F2F, 0xFFE91E63, 0xFF7B1FA2,
            0xFFE65100, 0xFFF57C00, 0xFFFBC02D, 0xFF795548,
        ).map { it.toInt() }
    }
}
