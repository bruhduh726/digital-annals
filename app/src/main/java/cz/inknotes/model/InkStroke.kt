package cz.inknotes.model

import kotlinx.serialization.Serializable

/**
 * File-format stroke model shared by all document types (pure Kotlin, no Android).
 * Coordinates are document units; inputs are stored as parallel arrays to keep files compact.
 */
@Serializable
data class InkStroke(
    val brush: InkBrush,
    val x: List<Float>,
    val y: List<Float>,
    /** Milliseconds since the stroke started. */
    val t: List<Long>,
    /** Pressure in 0..1, or null if the device reported none. */
    val p: List<Float>? = null,
    /** Tilt in radians, or null. */
    val tilt: List<Float>? = null,
    /** Orientation in radians, or null. */
    val orient: List<Float>? = null,
) {
    val size: Int get() = x.size

    init {
        require(y.size == x.size && t.size == x.size) { "x, y and t must have the same length" }
        require(p == null || p.size == x.size) { "p has the wrong length" }
        require(tilt == null || tilt.size == x.size) { "tilt has the wrong length" }
        require(orient == null || orient.size == x.size) { "orient has the wrong length" }
    }
}

@Serializable
data class InkBrush(
    /** Brush family id, e.g. [PRESSURE_PEN]. */
    val family: String,
    /** Color as `#AARRGGBB`. */
    val color: String,
    /** Width in document units. */
    val size: Float,
    val epsilon: Float,
) {
    val argb: Int get() = parseArgb(color)

    companion object {
        const val PRESSURE_PEN = "pressure-pen"

        fun colorString(argb: Int): String = "#%08X".format(argb)

        fun parseArgb(color: String): Int {
            val hex = color.removePrefix("#")
            val value = hex.toLong(16)
            return when (hex.length) {
                8 -> value.toInt()
                6 -> (0xFF000000 or value).toInt()
                else -> throw IllegalArgumentException("Bad color: $color")
            }
        }
    }
}
