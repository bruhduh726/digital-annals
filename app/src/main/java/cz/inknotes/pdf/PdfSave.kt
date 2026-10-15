package cz.inknotes.pdf

import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSObjectKey
import com.tom_roush.pdfbox.io.RandomAccessBuffer
import com.tom_roush.pdfbox.io.RandomAccessRead
import com.tom_roush.pdfbox.pdfwriter.COSWriter
import com.tom_roush.pdfbox.pdmodel.PDDocument
import java.io.ByteArrayOutputStream
import java.io.OutputStream

/** Incremental PDF saves (the original bytes stay untouched; changes are appended). */
object PdfSave {

    /** What an incremental save wrote: the object numbers PdfBox assigned, and the new file end. */
    class Saved(val keys: Map<COSBase, COSObjectKey>, val startXref: Long, val length: Long)

    /**
     * Writes [doc], loaded from [original] ([originalLength] bytes), as an incremental update to
     * [out]: the original bytes are streamed through, and only the appended update is buffered.
     * PdfBox 2.0 sets the new trailer's /Size from the objects of this update only (e.g. deleting
     * a page wrote /Size 3 for a file with thousands of objects); readers use the newest trailer,
     * so /Size is corrected to cover every object number.
     */
    fun incremental(doc: PDDocument, original: RandomAccessRead, originalLength: Long, out: OutputStream): Saved {
        val known = doc.document.xrefTable.keys.maxOfOrNull { it.number } ?: 0L
        val split = SplitStream(out, originalLength)
        val writer = COSWriter(split, original)
        try {
            writer.write(doc)
        } finally {
            writer.close()
        }
        val keys = writer.objectKeys
        val tail = fixSize(split.tail.toByteArray(), maxOf(known, keys.values.maxOfOrNull { it.number } ?: 0L))
        out.write(tail)
        out.flush()
        val startXref = Regex("""startxref\s+(\d+)""").findAll(String(tail, Charsets.ISO_8859_1)).last().groupValues[1].toLong()
        return Saved(keys, startXref, originalLength + tail.size)
    }

    /** For tests and small documents held in memory. */
    fun incremental(doc: PDDocument, original: ByteArray): ByteArray =
        ByteArrayOutputStream().also { incremental(doc, RandomAccessBuffer(original), original.size.toLong(), it) }.toByteArray()

    /** Raises the last /Size in [tail] (the appended update) to cover [highestKnown] and the objects in [tail]. */
    internal fun fixSize(tail: ByteArray, highestKnown: Long): ByteArray {
        val text = String(tail, Charsets.ISO_8859_1)
        val written = Regex("""(?m)^(\d+) 0 obj\b""").findAll(text).maxOfOrNull { it.groupValues[1].toLong() } ?: 0L
        val needed = maxOf(highestKnown, written) + 1
        val size = Regex("""/Size (\d+)""").findAll(text).lastOrNull() ?: return tail
        if (size.groupValues[1].toLong() >= needed) return tail
        // The trailer follows the xref table, so startxref (pointing at the table) stays valid.
        return text.replaceRange(size.range, "/Size $needed").toByteArray(Charsets.ISO_8859_1)
    }

    /** Passes the first [passThrough] bytes to [out]; keeps the rest in [tail]. Never closes [out]. */
    private class SplitStream(private val out: OutputStream, private var passThrough: Long) : OutputStream() {
        val tail = ByteArrayOutputStream()

        override fun write(b: Int) {
            if (passThrough > 0) { out.write(b); passThrough-- } else tail.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            val direct = minOf(len.toLong(), passThrough).toInt()
            if (direct > 0) { out.write(b, off, direct); passThrough -= direct }
            if (len > direct) tail.write(b, off + direct, len - direct)
        }

        override fun close() {} // the caller writes the tail afterwards
    }
}
