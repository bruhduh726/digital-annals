package cz.inknotes.svg

import cz.inknotes.model.InkStroke
import kotlinx.serialization.Serializable

/** Editable content of a sketch, stored as JSON inside the SVG's `<metadata id="inknotes-data">`. */
@Serializable
data class SketchData(
    val formatVersion: Int = FORMAT_VERSION,
    val app: String = "InkNotes",
    /** Logical page width in document units. */
    val pageWidth: Float = 1000f,
    /** Document units per millimetre (page width / 210 mm). */
    val unitsPerMm: Float = 1000f / 210f,
    /** Canvas background while editing: none, dots, lines or grid. */
    val background: String = "dots",
    val backgroundSpacingMm: Float = 5f,
    val strokes: List<InkStroke> = emptyList(),
) {
    companion object {
        const val FORMAT_VERSION = 1
    }
}

/** Export options for the visible SVG content (the metadata is always complete). */
data class SvgOptions(
    /** Opaque white background, for dark-theme Markdown viewers. */
    val whiteBackground: Boolean = false,
    /** Draw the dot grid into the exported image. */
    val dots: Boolean = false,
)
