package cz.inknotes.pdf

import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSFloat
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotation
import cz.inknotes.model.InkStroke
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.Deflater
import kotlin.math.abs
import kotlin.math.hypot

/**
 * One InkNotes `/Ink` annotation, built once and written either as PdfBox objects ([toCos]) or
 * directly as PDF text by [PdfAppend] ([writeTo]); both produce the same structure:
 *  - `/AP` appearance stream with the filled stroke outline (pressure-dependent width)
 *  - `/InkList` the simplified centre line, for readers that regenerate appearances
 *  - `/InkNotesData` the exact stroke JSON, compressed, so InkNotes restores editable strokes
 *  - `/NM` a unique name identifying the annotation across saves.
 */
internal class InkAnnotation private constructor(
    val name: String,
    /** llx, lly, urx, ury in PDF coordinates. */
    private val rect: FloatArray,
    private val color: FloatArray,
    private val alpha: Float,
    private val width: Float,
    private val inkList: FloatArray,
    private val date: String,
    private val appearance: ByteArray,
    private val data: ByteArray,
) {

    fun toCos(doc: PDDocument): PDAnnotation {
        val dict = COSDictionary()
        dict.setName(COSName.TYPE, "Annot")
        dict.setName(COSName.SUBTYPE, "Ink")
        dict.setItem(COSName.RECT, floats(*rect))
        dict.setInt(COSName.F, 4) // Print
        dict.setString(COSName.NM, name)
        dict.setString(COSName.T, AUTHOR)
        dict.setString(COSName.M, date)
        dict.setItem(COSName.C, floats(*color))
        if (alpha < 1f) dict.setFloat(COSName.CA, alpha)
        // Small dictionaries inline rather than as separate objects (smaller, faster files).
        dict.setItem(COSName.BS, COSDictionary().apply { setFloat(COSName.W, width); isDirect = true })
        dict.setItem(INK_LIST, COSArray().apply { add(floats(*inkList)) })
        val ap = doc.document.createCOSStream().apply {
            setName(COSName.TYPE, "XObject")
            setName(COSName.SUBTYPE, "Form")
            setItem(COSName.BBOX, floats(*rect))
            if (alpha < 1f) setItem(COSName.RESOURCES, resources())
            createOutputStream(COSName.FLATE_DECODE).use { it.write(appearance) }
        }
        dict.setItem(COSName.AP, COSDictionary().apply { setItem(COSName.N, ap); isDirect = true })
        // Streams come from the document's scratch file: a bare COSStream() creates its own,
        // which reserves ~400 KB up front, so a few hundred new strokes ran out of memory.
        val dataStream: COSStream = doc.document.createCOSStream().apply {
            createOutputStream(COSName.FLATE_DECODE).use { it.write(data) }
        }
        dict.setItem(DATA_KEY, dataStream)
        return PDAnnotation.createAnnotation(dict)
    }

    private fun resources() = COSDictionary().apply {
        val gs = COSDictionary().apply { setName(COSName.TYPE, "ExtGState"); setFloat(COSName.CA_NS, alpha); setFloat(COSName.CA, alpha) }
        setItem(COSName.EXT_G_STATE, COSDictionary().apply { setItem(COSName.getPDFName("GS0"), gs) })
    }

    /** Writes the annotation and its two streams as new objects; returns the annotation's number. */
    fun writeTo(w: PdfAppend.Writer, deflater: Deflater): Long {
        val apNum = w.newNumber()
        val dataNum = w.newNumber()
        val annotNum = w.newNumber()
        val bbox = arr(rect)
        val res = if (alpha < 1f) " /Resources << /ExtGState << /GS0 << /Type /ExtGState /ca ${num(alpha)} /CA ${num(alpha)} >> >> >>" else ""
        w.stream(apNum, "/Type /XObject /Subtype /Form /BBox $bbox$res", deflate(deflater, appearance))
        w.stream(dataNum, "", deflate(deflater, data))
        val sb = StringBuilder(256 + inkList.size * 8)
        sb.append("<< /Type /Annot /Subtype /Ink /Rect ").append(bbox)
            .append(" /F 4 /NM ").append(literal(name)).append(" /T ").append(literal(AUTHOR))
            .append(" /M ").append(literal(date)).append(" /C ").append(arr(color))
        if (alpha < 1f) sb.append(" /CA ").append(num(alpha))
        sb.append(" /BS << /W ").append(num(width)).append(" >> /InkList [").append(arr(inkList)).append(']')
            .append(" /AP << /N ").append(apNum).append(" 0 R >> /InkNotesData ").append(dataNum).append(" 0 R >>")
        w.obj(annotNum, sb.toString())
        return annotNum
    }

    companion object {
        val DATA_KEY: COSName = COSName.getPDFName("InkNotesData")
        private val INK_LIST = COSName.getPDFName("InkList")
        private const val AUTHOR = "InkNotes"
        /** /InkList simplification tolerance in points (0.035 mm): invisible, ~4x fewer numbers to store and parse. */
        private const val INK_LIST_TOLERANCE = 0.1f
        private val json = Json { ignoreUnknownKeys = true }

        /** [llx] and [ury] of the page's crop box map page units (top-left origin) to PDF coordinates. */
        fun of(s: PdfInk.PageStroke, name: String, llx: Float, ury: Float, now: Date = Date()): InkAnnotation {
            val stroke = s.stroke
            val px = { x: Float -> llx + x }
            val py = { y: Float -> ury - y }
            val polys = s.outlines.filter { it.size >= 6 }.map { poly -> FloatArray(poly.size) { i -> if (i % 2 == 0) px(poly[i]) else py(poly[i]) } }
            var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE
            var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
            fun include(x: Float, y: Float, r: Float) {
                minX = minOf(minX, x - r); maxX = maxOf(maxX, x + r)
                minY = minOf(minY, y - r); maxY = maxOf(maxY, y + r)
            }
            for (p in polys) { var i = 0; while (i + 1 < p.size) { include(p[i], p[i + 1], 0f); i += 2 } }
            // No outline (should not happen): bound the centre line so the stroke is still stored.
            if (polys.isEmpty()) for (i in 0 until stroke.size) include(px(stroke.x[i]), py(stroke.y[i]), stroke.brush.size / 2 + 1)
            if (minX > maxX) { minX = llx; maxX = llx + 1; minY = ury - 1; maxY = ury }
            val rect = floatArrayOf(r2(minX - 1), r2(minY - 1), r2(maxX + 1), r2(maxY + 1))
            val argb = stroke.brush.argb
            val color = floatArrayOf(r3(((argb shr 16) and 0xFF) / 255f), r3(((argb shr 8) and 0xFF) / 255f), r3((argb and 0xFF) / 255f))
            val alpha = r3(((argb ushr 24) and 0xFF) / 255f)
            val line = simplify(stroke.x, stroke.y, INK_LIST_TOLERANCE)
            val inkList = FloatArray(line.size) { i -> r2(if (i % 2 == 0) px(line[i]) else py(line[i])) }
            return InkAnnotation(
                name = name, rect = rect, color = color, alpha = alpha, width = stroke.brush.size, inkList = inkList,
                date = pdfDate(now), appearance = appearanceContent(polys, color, alpha),
                data = json.encodeToString(InkStroke.serializer(), stroke).toByteArray(Charsets.UTF_8),
            )
        }

        /** Fills the outline polygons (BBox equals the annotation rect, so no matrix). */
        private fun appearanceContent(polys: List<FloatArray>, c: FloatArray, alpha: Float): ByteArray {
            val sb = StringBuilder()
            if (alpha < 1f) sb.append("/GS0 gs\n")
            sb.append(num(c[0])).append(' ').append(num(c[1])).append(' ').append(num(c[2])).append(" rg\n")
            for (p in polys) {
                sb.append(num(r2(p[0]))).append(' ').append(num(r2(p[1]))).append(" m\n")
                var i = 2
                while (i + 1 < p.size) {
                    sb.append(num(r2(p[i]))).append(' ').append(num(r2(p[i + 1]))).append(" l\n")
                    i += 2
                }
                sb.append("h\n")
            }
            if (polys.isNotEmpty()) sb.append("f\n")
            return sb.toString().toByteArray(Charsets.US_ASCII)
        }

        /**
         * Ramer-Douglas-Peucker simplification of a polyline; returns interleaved x,y of the kept
         * points (always the first and last).
         */
        fun simplify(xs: List<Float>, ys: List<Float>, tolerance: Float): FloatArray {
            val n = xs.size
            if (n <= 2) return FloatArray(n * 2) { i -> if (i % 2 == 0) xs[i / 2] else ys[i / 2] }
            val keep = BooleanArray(n)
            keep[0] = true; keep[n - 1] = true
            val stack = ArrayDeque<Long>()
            stack.addLast(pack(0, n - 1))
            while (stack.isNotEmpty()) {
                val seg = stack.removeLast()
                val a = (seg ushr 32).toInt(); val b = seg.toInt()
                val dx = xs[b] - xs[a]; val dy = ys[b] - ys[a]
                val len = hypot(dx, dy)
                var worst = -1; var worstDist = tolerance
                for (i in a + 1 until b) {
                    val d = if (len < 1e-6f) hypot(xs[i] - xs[a], ys[i] - ys[a])
                    else abs(dy * (xs[i] - xs[a]) - dx * (ys[i] - ys[a])) / len
                    if (d > worstDist) { worstDist = d; worst = i }
                }
                if (worst >= 0) {
                    keep[worst] = true
                    stack.addLast(pack(a, worst)); stack.addLast(pack(worst, b))
                }
            }
            var count = 0
            for (k in keep) if (k) count++
            val out = FloatArray(count * 2)
            var j = 0
            for (i in 0 until n) if (keep[i]) { out[j++] = xs[i]; out[j++] = ys[i] }
            return out
        }

        private fun pack(a: Int, b: Int) = (a.toLong() shl 32) or (b.toLong() and 0xFFFFFFFFL)

        private fun deflate(deflater: Deflater, input: ByteArray): ByteArray {
            deflater.reset()
            deflater.setInput(input)
            deflater.finish()
            val out = ByteArrayOutputStream(input.size / 3 + 64)
            val buf = ByteArray(8192)
            while (!deflater.finished()) out.write(buf, 0, deflater.deflate(buf))
            return out.toByteArray()
        }

        private fun floats(vararg v: Float) = COSArray().apply { v.forEach { add(COSFloat(it)) } }

        private fun arr(v: FloatArray) = v.joinToString(" ", "[", "]") { num(it) }

        /** A PDF literal string; only used for our own ASCII values. */
        private fun literal(s: String): String {
            require(s.all { it in ' '..'~' && it != '(' && it != ')' && it != '\\' }) { "unexpected characters in $s" }
            return "($s)"
        }

        private fun r2(v: Float) = Math.round(v * 100f) / 100f
        private fun r3(v: Float) = Math.round(v * 1000f) / 1000f

        /** Plain decimal (PDF has no exponent notation), at most 4 decimals. */
        fun num(v: Float): String {
            if (v == Math.round(v).toFloat() && abs(v) < 1e9f) return Math.round(v).toString()
            return java.math.BigDecimal(v.toDouble()).setScale(4, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
        }

        private fun pdfDate(d: Date): String =
            "D:" + SimpleDateFormat("yyyyMMddHHmmss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(d) + "Z"
    }
}
