package cz.inknotes.svg

import kotlinx.serialization.json.Json
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToLong

/**
 * Writes a sketch as a standalone SVG: each stroke is a filled `<path>` of its outline polygons
 * (so pressure-dependent width looks the same everywhere), plus the editable stroke data as JSON
 * in `<metadata id="inknotes-data">`.
 */
object SvgWriter {

    /** CSS pixels per document unit: a 1000-unit page renders at A4 width (210 mm at 96 dpi). */
    const val PX_PER_UNIT = 96f / 25.4f * 210f / 1000f

    const val PADDING = 12f

    private val json = Json { encodeDefaults = true }

    /**
     * @param outlines per stroke (same order as [SketchData.strokes]), its closed outline
     *   polygons as interleaved x,y document coordinates.
     */
    fun write(data: SketchData, outlines: List<List<FloatArray>>, options: SvgOptions = SvgOptions()): String {
        require(outlines.size == data.strokes.size) { "one outline list per stroke" }
        val box = viewBox(outlines)
        val sb = StringBuilder(4096 + data.strokes.size * 2048)
        sb.append("""<?xml version="1.0" encoding="UTF-8"?>""").append('\n')
        sb.append("<!-- Created with Digital Annals. The editable strokes are stored in <metadata>. -->\n")
        sb.append("""<svg xmlns="http://www.w3.org/2000/svg" version="1.1"""")
        sb.append(""" viewBox="${n(box.x)} ${n(box.y)} ${n(box.w)} ${n(box.h)}"""")
        sb.append(""" width="${n(box.w * PX_PER_UNIT)}" height="${n(box.h * PX_PER_UNIT)}">""").append('\n')

        sb.append("""<metadata id="inknotes-data"><![CDATA[""")
        sb.append(json.encodeToString(SketchData.serializer(), data).replace("]]>", "]]]]><![CDATA[>"))
        sb.append("]]></metadata>\n")

        if (options.whiteBackground) {
            sb.append("""<rect x="${n(box.x)}" y="${n(box.y)}" width="${n(box.w)}" height="${n(box.h)}" fill="#ffffff"/>""").append('\n')
        }
        if (options.dots) appendDots(sb, data, box)

        for ((i, stroke) in data.strokes.withIndex()) {
            val polys = outlines[i]
            if (polys.isEmpty()) continue
            val argb = stroke.brush.argb
            sb.append("<path fill=\"#").append("%06x".format(argb and 0xFFFFFF)).append('"')
            val alpha = (argb ushr 24) and 0xFF
            if (alpha < 255) sb.append(" fill-opacity=\"").append(n(alpha / 255f)).append('"')
            sb.append(" d=\"")
            for (poly in polys) appendPolygon(sb, poly)
            sb.append("\"/>\n")
        }
        sb.append("</svg>\n")
        return sb.toString()
    }

    data class Box(val x: Float, val y: Float, val w: Float, val h: Float)

    /** Bounding box of all outlines plus padding; a small default box when empty. */
    fun viewBox(outlines: List<List<FloatArray>>): Box {
        var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
        for (polys in outlines) for (poly in polys) {
            var i = 0
            while (i + 1 < poly.size) {
                val x = poly[i]; val y = poly[i + 1]
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
                i += 2
            }
        }
        if (minX > maxX) return Box(0f, 0f, 1000f, 100f)
        val x = floor(minX - PADDING)
        val y = floor(minY - PADDING)
        return Box(x, y, ceil(maxX + PADDING) - x, ceil(maxY + PADDING) - y)
    }

    private fun appendPolygon(sb: StringBuilder, poly: FloatArray) {
        if (poly.size < 6) return
        sb.append('M').append(n(poly[0])).append(',').append(n(poly[1]))
        var i = 2
        while (i + 1 < poly.size) {
            sb.append(' ').append(n(poly[i])).append(',').append(n(poly[i + 1]))
            i += 2
        }
        sb.append('Z')
    }

    /** Dot grid aligned to the document origin, as a pattern so the file stays small. */
    private fun appendDots(sb: StringBuilder, data: SketchData, box: Box) {
        val spacing = data.backgroundSpacingMm * data.unitsPerMm
        val r = 0.25f * data.unitsPerMm
        sb.append("<defs><pattern id=\"inknotes-dots\" patternUnits=\"userSpaceOnUse\"")
        sb.append(" width=\"${n(spacing)}\" height=\"${n(spacing)}\">")
        sb.append("<circle cx=\"0\" cy=\"0\" r=\"${n(r)}\" fill=\"#a8a8a8\"/>")
        sb.append("<circle cx=\"${n(spacing)}\" cy=\"0\" r=\"${n(r)}\" fill=\"#a8a8a8\"/>")
        sb.append("<circle cx=\"0\" cy=\"${n(spacing)}\" r=\"${n(r)}\" fill=\"#a8a8a8\"/>")
        sb.append("<circle cx=\"${n(spacing)}\" cy=\"${n(spacing)}\" r=\"${n(r)}\" fill=\"#a8a8a8\"/>")
        sb.append("</pattern></defs>\n")
        sb.append("<rect x=\"${n(box.x)}\" y=\"${n(box.y)}\" width=\"${n(box.w)}\" height=\"${n(box.h)}\" fill=\"url(#inknotes-dots)\"/>\n")
    }

    /** Number with at most 2 decimals, no trailing zeros, no exponent. */
    fun n(v: Float): String {
        val scaled = (v * 100.0).roundToLong()
        val negative = scaled < 0
        val abs = if (negative) -scaled else scaled
        val intPart = abs / 100
        val frac = (abs % 100).toInt()
        val sb = StringBuilder()
        if (negative && (intPart != 0L || frac != 0)) sb.append('-')
        sb.append(intPart)
        if (frac != 0) {
            sb.append('.')
            if (frac % 10 == 0) sb.append(frac / 10) else sb.append(if (frac < 10) "0$frac" else frac.toString())
        }
        return sb.toString()
    }
}
