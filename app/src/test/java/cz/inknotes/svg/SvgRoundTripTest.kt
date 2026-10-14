package cz.inknotes.svg

import cz.inknotes.model.InkBrush
import cz.inknotes.model.InkStroke
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SvgRoundTripTest {

    private val brush = InkBrush(InkBrush.PRESSURE_PEN, InkBrush.colorString(0xFF1E4FD8.toInt()), 2.5f, 0.05f)

    private val stroke = InkStroke(
        brush = brush,
        x = listOf(10f, 20.5f, 31.25f),
        y = listOf(5f, 6f, 7.75f),
        t = listOf(0L, 8L, 16L),
        p = listOf(0.2f, 0.55f, 0.9f),
    )

    private val outline = listOf(floatArrayOf(9f, 4f, 32f, 6f, 33f, 9f, 8f, 7f))

    @Test
    fun strokesSurviveRoundTripIncludingPressure() {
        val data = SketchData(background = "grid", backgroundSpacingMm = 7f, strokes = listOf(stroke, stroke.copy(p = null)))
        val svg = SvgWriter.write(data, listOf(outline, outline))
        assertEquals(data, SvgReader.read(svg))
    }

    @Test
    fun svgIsWellFormedEnoughForViewers() {
        val svg = SvgWriter.write(SketchData(strokes = listOf(stroke)), listOf(outline))
        assertTrue(svg.startsWith("<?xml"))
        assertTrue(svg.contains("""xmlns="http://www.w3.org/2000/svg""""))
        assertTrue(svg.contains("""<path fill="#1e4fd8" d="M9,4 32,6 33,9 8,7Z"/>"""))
        assertTrue(svg.trimEnd().endsWith("</svg>"))
    }

    @Test
    fun viewBoxIsOutlineBoundsPlusPadding() {
        val box = SvgWriter.viewBox(listOf(outline))
        assertEquals(8f - SvgWriter.PADDING, box.x) // min x of the outline is 8
        assertEquals(4f - SvgWriter.PADDING, box.y)
        assertEquals(33f + SvgWriter.PADDING - box.x, box.w)
        assertEquals(9f + SvgWriter.PADDING - box.y, box.h)
    }

    @Test
    fun translucentColorsGetFillOpacity() {
        val half = stroke.copy(brush = brush.copy(color = "#80FF0000"))
        val svg = SvgWriter.write(SketchData(strokes = listOf(half)), listOf(outline))
        assertTrue(svg.contains("""fill="#ff0000" fill-opacity="0.5""""))
    }

    @Test
    fun optionsAddBackgroundAndDots() {
        val svg = SvgWriter.write(SketchData(strokes = listOf(stroke)), listOf(outline), SvgOptions(whiteBackground = true, dots = true))
        assertTrue(svg.contains("""fill="#ffffff""""))
        assertTrue(svg.contains("url(#inknotes-dots)"))
        // Metadata still parses with the extra elements present.
        assertEquals(1, SvgReader.read(svg)!!.strokes.size)
    }

    @Test
    fun foreignSvgHasNoData() {
        assertNull(SvgReader.read("""<svg xmlns="http://www.w3.org/2000/svg"><rect/></svg>"""))
    }

    @Test(expected = SvgReader.UnsupportedVersionException::class)
    fun newerFormatIsRejected() {
        SvgReader.read("""<svg><metadata id="inknotes-data"><![CDATA[{"formatVersion":99}]]></metadata></svg>""")
    }

    @Test
    fun numberFormatting() {
        assertEquals("0", SvgWriter.n(0f))
        assertEquals("12.5", SvgWriter.n(12.5f))
        assertEquals("12.05", SvgWriter.n(12.05f))
        assertEquals("-3.1", SvgWriter.n(-3.1f))
        assertEquals("0", SvgWriter.n(-0.001f))
        assertEquals("1000", SvgWriter.n(999.999f))
    }

    @Test
    fun emptySketchStillProducesValidSvg() {
        val svg = SvgWriter.write(SketchData(), emptyList())
        assertTrue(svg.contains("""viewBox="0 0 1000 100""""))
        assertEquals(0, SvgReader.read(svg)!!.strokes.size)
    }
}
