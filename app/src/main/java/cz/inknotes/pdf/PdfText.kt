package cz.inknotes.pdf

import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSBoolean
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSFloat
import com.tom_roush.pdfbox.cos.COSInteger
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSNull
import com.tom_roush.pdfbox.cos.COSObject
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.cos.COSString
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle

/**
 * Parsed PDF values written back as PDF syntax, for [PdfAppend] to copy small dictionaries (the
 * page tree node, a page's resources) into an update. Returns null for anything it cannot write
 * exactly (direct streams, references without an object number), so the caller falls back to PdfBox.
 */
internal object PdfText {

    fun of(value: COSBase?, ref: (COSBase?) -> PdfStructure.Ref?): String? = StringBuilder().let { if (write(value, ref, it)) it.toString() else null }

    fun of(name: COSName): String? = of(name) { null }

    fun rect(r: PDRectangle): String = "[${num(r.lowerLeftX)} ${num(r.lowerLeftY)} ${num(r.upperRightX)} ${num(r.upperRightY)}]"

    private fun write(v: COSBase?, ref: (COSBase?) -> PdfStructure.Ref?, sb: StringBuilder): Boolean {
        // Objects created since loading are held directly but were written as their own objects.
        if ((v is COSDictionary || v is COSArray) && ref(v) != null) {
            sb.append(ref(v))
            return true
        }
        when (v) {
            null, is COSNull -> sb.append("null")
            is COSObject -> sb.append(ref(v) ?: return false)
            is COSStream -> return false
            is COSDictionary -> {
                sb.append("<<")
                for ((k, item) in v.entrySet()) {
                    sb.append(' ')
                    if (!write(k, ref, sb)) return false
                    sb.append(' ')
                    if (!write(item, ref, sb)) return false
                }
                sb.append(" >>")
            }
            is COSArray -> {
                sb.append('[')
                for (i in 0 until v.size()) {
                    if (i > 0) sb.append(' ')
                    if (!write(v.get(i), ref, sb)) return false
                }
                sb.append(']')
            }
            is COSName -> {
                sb.append('/')
                for (b in v.name.toByteArray(Charsets.UTF_8)) {
                    val c = b.toInt() and 0xFF
                    if (c in 0x21..0x7E && c.toChar() !in "#/()<>[]{}%") sb.append(c.toChar()) else sb.append('#').append("%02X".format(c))
                }
            }
            is COSInteger -> sb.append(v.longValue())
            is COSFloat -> sb.append(num(v.floatValue()))
            is COSBoolean -> sb.append(v.value)
            is COSString -> sb.append('<').append(v.bytes.joinToString("") { "%02X".format(it) }).append('>')
            else -> return false
        }
        return true
    }

    private fun num(f: Float): String = java.math.BigDecimal(f.toString()).stripTrailingZeros().toPlainString()
}
