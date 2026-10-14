package cz.inknotes.debug

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.widget.ScrollView
import android.widget.TextView
import androidx.ink.brush.Brush
import androidx.ink.brush.InputToolType
import androidx.ink.brush.StockBrushes
import androidx.ink.strokes.MutableStrokeInputBatch
import androidx.ink.strokes.Stroke
import androidx.ink.strokes.StrokeInput
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import cz.inknotes.canvas.InkConvert
import cz.inknotes.pdf.NotebookFactory
import cz.inknotes.pdf.PdfInk
import java.io.File
import kotlin.concurrent.thread
import kotlin.math.sin

/**
 * Debug builds only: P0 PDF spike. Measures rendering, writing /Ink annotations with pressure
 * data, incremental saves, reading back, and notebook creation on the device. Input and output
 * live in Download/inknotes-spike/. Results are logged (tag InkNotesSpike) and written to report.txt.
 */
class PdfSpikeActivity : Activity() {

    private val dir = File("/storage/emulated/0/Download/inknotes-spike")
    private val report = StringBuilder()
    private lateinit var view: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        view = TextView(this).apply { textSize = 15f; setPadding(32, 32, 32, 32) }
        setContentView(ScrollView(this).apply { addView(view) })
        thread {
            runCatching { runSpike() }.onFailure { log("FAILED: ${Log.getStackTraceString(it)}") }
            File(dir, "report.txt").writeText(report.toString())
            log("done")
        }
    }

    private fun runSpike() {
        PDFBoxResourceLoader.init(applicationContext)
        val input = File(dir, intent.getStringExtra("input") ?: "paper-100p.pdf")
        log("input ${input.name}: ${input.length() / 1024} KB")

        // 1. Android PdfRenderer: open and render pages at screen resolution.
        timed("PdfRenderer open + page count") {
            renderer(input).use { log("  pages=${it.pageCount}") }
        }
        renderer(input).use { r ->
            for (p in listOf(0, 49, 99).filter { it < r.pageCount }) timed("render page ${p + 1} at 2000 px") { renderPng(r, p, 2000, "render-p${p + 1}.png") }
        }

        // 2. PdfBox: load, add ink to two pages, incremental save.
        val annotated = File(dir, "annotated.pdf")
        val strokes = sampleStrokes(40)
        val load = MemoryUsageSetting.setupMixed(32L * 1024 * 1024)
        timed("PdfBox load + write 2x40 strokes + saveIncremental") {
            PDDocument.load(input, load).use { doc ->
                PdfInk.write(doc, 0, strokes)
                PdfInk.write(doc, 49, strokes)
                annotated.outputStream().use { doc.saveIncremental(it) }
            }
        }
        log("  annotated.pdf ${annotated.length() / 1024} KB (+${(annotated.length() - input.length()) / 1024} KB)")
        mem()

        // 3. Second edit on the annotated file: replace page 1 strokes (typical save while writing).
        val annotated2 = File(dir, "annotated2.pdf")
        timed("reload + replace page 1 strokes + saveIncremental") {
            PDDocument.load(annotated, load).use { doc ->
                PdfInk.write(doc, 0, strokes.take(10))
                annotated2.outputStream().use { doc.saveIncremental(it) }
            }
        }
        log("  annotated2.pdf ${annotated2.length() / 1024} KB")

        // 4. Read back and compare.
        timed("reload + read strokes") {
            PDDocument.load(annotated2, load).use { doc ->
                val p1 = PdfInk.read(doc, 0)
                val p50 = PdfInk.read(doc, 49)
                val same = p50 == strokes.map { it.stroke }
                log("  page1=${p1.size} page50=${p50.size} page50 identical incl. pressure=$same")
                log("  annotations page1 total=${doc.getPage(0).annotations.size}")
            }
        }

        // 5. Does Android's renderer draw annotations? (decides how the app draws stored ink)
        renderer(annotated2).use { r ->
            renderPng(r, 49, 1200, "annotated-p50-display.png", PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            renderPng(r, 49, 1200, "annotated-p50-print.png", PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
        }

        // 6. Notebook: 100 A4 pages with a 5 mm dot grid.
        val notebook = File(dir, "notebook-100p.pdf")
        timed("create 100-page dotted notebook") { NotebookFactory.create(notebook, NotebookFactory.Spec(pages = 100)) }
        log("  notebook ${notebook.length() / 1024} KB")
        renderer(notebook).use { r -> timed("render notebook page 1") { renderPng(r, 0, 2000, "notebook-p1.png") } }
        val notebookInk = File(dir, "notebook-annotated.pdf")
        timed("notebook: write 40 strokes on page 3 + saveIncremental") {
            PDDocument.load(notebook, load).use { doc ->
                PdfInk.write(doc, 2, strokes)
                notebookInk.outputStream().use { doc.saveIncremental(it) }
            }
        }
        mem()

        // 7. A writing session as the app will do it: 20 autosaves, each adding 5 strokes. Every
        //    save reopens the file, writes the page, saves incrementally to a temp file and replaces
        //    the original atomically.
        val session = File(dir, "session.pdf")
        notebook.copyTo(session, overwrite = true)
        val all = sampleStrokes(100)
        val times = ArrayList<Long>()
        for (i in 1..20) {
            val t0 = SystemClock.elapsedRealtime()
            PDDocument.load(session, load).use { doc ->
                PdfInk.write(doc, 2, all.take(i * 5))
                val tmp = File(dir, ".session.pdf.tmp")
                tmp.outputStream().use { doc.saveIncremental(it) }
                tmp.renameTo(session)
            }
            times += SystemClock.elapsedRealtime() - t0
        }
        log("session: 20 autosaves of +5 strokes: avg ${times.average().toInt()} ms, last ${times.last()} ms")
        log("  session.pdf after 20 saves: ${session.length() / 1024} KB (notebook was ${notebook.length() / 1024} KB)")
        PDDocument.load(session, load).use { doc -> log("  read back ${PdfInk.read(doc, 2).size} strokes on page 3") }
        val compact = File(dir, "session-compact.pdf")
        timed("compaction: full save") { PDDocument.load(session, load).use { it.save(compact) } }
        log("  compacted: ${compact.length() / 1024} KB")
        PDDocument.load(compact, load).use { doc -> log("  compacted read back ${PdfInk.read(doc, 2).size} strokes") }
        val paperCompact = File(dir, "paper-compact.pdf")
        timed("full save of the 100-page paper with ink") { PDDocument.load(annotated2, load).use { it.save(paperCompact) } }
        log("  paper: original ${input.length() / 1024} KB, full save ${paperCompact.length() / 1024} KB")
    }

    /** Wavy handwriting-like strokes with varying pressure, in page units (pt, top-left origin). */
    private fun sampleStrokes(count: Int): List<PdfInk.PageStroke> {
        val family = StockBrushes.pressurePen()
        return (0 until count).map { k ->
            val brush = Brush.createWithColorIntArgb(family, if (k % 3 == 0) Color.BLUE else Color.BLACK, 1.2f, 0.02f)
            val batch = MutableStrokeInputBatch()
            val y0 = 80f + (k % 20) * 30f
            val x0 = 60f + (k / 20) * 250f
            for (i in 0..60) {
                val t = i / 60f
                batch.add(
                    StrokeInput.create(
                        x = x0 + t * 200f, y = y0 + 8f * sin(t * 12f + k), elapsedTimeMillis = i * 8L,
                        toolType = InputToolType.STYLUS, pressure = 0.2f + 0.7f * t,
                    ),
                )
            }
            val stroke = Stroke(brush, batch)
            PdfInk.PageStroke(InkConvert.toModel(stroke), InkConvert.outlines(stroke))
        }
    }

    private fun renderer(f: File) = PdfRenderer(ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY))

    private fun renderPng(r: PdfRenderer, index: Int, width: Int, name: String, mode: Int = PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY) {
        r.openPage(index).use { page ->
            val height = (width.toFloat() * page.height / page.width).toInt()
            val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(Color.WHITE)
            page.render(bmp, null, null, mode)
            File(dir, name).outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bmp.recycle()
        }
    }

    private inline fun timed(label: String, block: () -> Unit) {
        val t0 = SystemClock.elapsedRealtime()
        block()
        log("$label: ${SystemClock.elapsedRealtime() - t0} ms")
    }

    private fun mem() {
        val rt = Runtime.getRuntime()
        log("  heap used ${(rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)} MB of max ${rt.maxMemory() / (1024 * 1024)} MB")
    }

    private fun log(s: String) {
        Log.i("InkNotesSpike", s)
        report.appendLine(s)
        runOnUiThread { view.text = report.toString() }
    }
}
