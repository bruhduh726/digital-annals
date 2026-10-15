package cz.inknotes.pdf

import com.tom_roush.pdfbox.pdmodel.PDDocument
import java.io.ByteArrayOutputStream

/** Incremental PDF saves (the original bytes stay untouched; changes are appended). */
object PdfSave {

    /**
     * [PDDocument.saveIncremental] of [doc], loaded from [original]. PdfBox 2.0 sets the new
     * trailer's /Size from the objects of this update only, so e.g. deleting a page (which writes
     * just objects 1 and 2) declared /Size 3 for a file with thousands of objects. Readers use
     * the newest trailer, so the /Size is corrected to cover every object number.
     */
    fun incremental(doc: PDDocument, original: ByteArray): ByteArray {
        val bytes = ByteArrayOutputStream().also { doc.saveIncremental(it) }.toByteArray()
        val known = doc.document.xrefTable.keys.maxOfOrNull { it.number } ?: 0L
        return fixSize(bytes, original.size, known)
    }

    /** Raises the last /Size after [start] to cover [highestKnown] and the objects written after [start]. */
    internal fun fixSize(bytes: ByteArray, start: Int, highestKnown: Long): ByteArray {
        if (start !in 0..bytes.size) return bytes
        val tail = String(bytes, start, bytes.size - start, Charsets.ISO_8859_1)
        val written = Regex("""(?m)^(\d+) 0 obj\b""").findAll(tail).maxOfOrNull { it.groupValues[1].toLong() } ?: 0L
        val needed = maxOf(highestKnown, written) + 1
        val size = Regex("""/Size (\d+)""").findAll(tail).lastOrNull() ?: return bytes
        if (size.groupValues[1].toLong() >= needed) return bytes
        // The trailer follows the xref table, so startxref (pointing at the table) stays valid.
        val fixed = tail.replaceRange(size.range, "/Size $needed")
        return bytes.copyOfRange(0, start) + fixed.toByteArray(Charsets.ISO_8859_1)
    }
}
