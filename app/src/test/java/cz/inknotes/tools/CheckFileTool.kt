package cz.inknotes.tools

import com.tom_roush.pdfbox.io.RandomAccessBufferedFileInputStream
import com.tom_roush.pdfbox.pdfparser.PDFParser
import cz.inknotes.pdf.PdfInk
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Not a test: strictly parses a real file (CHECK_PDF=path) and prints pages and strokes, to verify saves from the device. */
class CheckFileTool {
    @Test
    fun check() {
        val path = System.getenv("CHECK_PDF")
        assumeTrue(path != null)
        // Strict parsing fails on any wrong cross-reference offset instead of repairing it.
        val parser = PDFParser(RandomAccessBufferedFileInputStream(File(path!!)))
        parser.isLenient = false
        parser.parse()
        parser.pdDocument.use { doc ->
            val counts = (0 until doc.numberOfPages).map { PdfInk.read(doc, it).size }
            println("check: ${doc.numberOfPages} pages, strokes per page $counts, total ${counts.sum()}")
        }
    }
}
