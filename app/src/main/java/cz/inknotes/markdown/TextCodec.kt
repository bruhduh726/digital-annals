package cz.inknotes.markdown

/**
 * Reads text for editing with `\n` line endings and writes it back the way the file was:
 * CRLF files (e.g. written on Windows) stay CRLF, and a UTF-8 BOM is kept.
 */
object TextCodec {

    data class Format(val lineSeparator: String = "\n", val bom: Boolean = false)

    private val BOM = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())

    fun decode(bytes: ByteArray): Pair<String, Format> {
        val bom = bytes.size >= 3 && bytes[0] == BOM[0] && bytes[1] == BOM[1] && bytes[2] == BOM[2]
        val raw = String(bytes, if (bom) 3 else 0, bytes.size - if (bom) 3 else 0, Charsets.UTF_8)
        val crlf = Regex("\r\n").findAll(raw).count()
        val lf = raw.count { it == '\n' }
        // Majority wins for mixed files; lone \r (old Mac) becomes \n.
        val separator = if (crlf > 0 && crlf * 2 >= lf) "\r\n" else "\n"
        val text = raw.replace("\r\n", "\n").replace('\r', '\n')
        return text to Format(separator, bom)
    }

    fun encode(text: String, format: Format): ByteArray {
        val body = (if (format.lineSeparator == "\n") text else text.replace("\n", format.lineSeparator)).toByteArray(Charsets.UTF_8)
        return if (format.bom) BOM + body else body
    }
}
