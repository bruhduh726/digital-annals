package cz.inknotes.tools

import com.tom_roush.pdfbox.pdmodel.PDDocument
import cz.inknotes.pdf.NotebookFactory
import cz.inknotes.pdf.PdfInk
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Not a test: builds a large notebook for performance measurements (-Dstress.src=... -Dstress.out=...). */
class StressFileTool {
    @Test
    fun build() {
        val src = System.getenv("STRESS_SRC")
        assumeTrue(src != null)
        val strokes = PDDocument.load(File(src!!)).use { PdfInk.read(it, 0) }
        val pages = 15
        val bytes = NotebookFactory.create(NotebookFactory.Spec(pages = pages))
        PDDocument.load(bytes).use { doc ->
            for (p in 0 until pages) {
                PdfInk.writeNew(doc, p, strokes.map { s ->
                    val outline = FloatArray(s.size * 2) { i -> if (i % 2 == 0) s.x[i / 2] else s.y[i / 2] }
                    PdfInk.PageStroke(s, listOf(outline))
                })
            }
            doc.save(File(System.getenv("STRESS_OUT")))
        }
        println("stress file: ${strokes.size * pages} strokes")
    }
}
