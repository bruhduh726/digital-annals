package cz.inknotes.live

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import androidx.ink.strokes.Stroke
import cz.inknotes.canvas.InkCanvasView
import cz.inknotes.canvas.InkConvert
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.lang.ref.WeakReference
import java.net.URLDecoder
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * PC live viewer: a tiny HTTP server on an Android *local* socket, so it is not on the network.
 * The PC reaches it over USB with `adb forward tcp:8765 localabstract:inknotes-live`
 * (tools/live-viewer.bat). Only adb (shell uid) and this app may connect.
 *
 * Routes: `/` viewer page, `/api/doc`, `/api/changes?doc=&since=` (long poll),
 * `/api/viewport`, `/api/page?doc=&i=&w=` (PDF page as PNG), and
 * `POST /api/show?doc=&x=&y=&w=&h=` which moves the tablet's view (dragging its frame on the PC).
 */
object LiveServer {

    const val SOCKET_NAME = "inknotes-live"
    private const val TAG = "InkNotes"
    private const val SHELL_UID = 2000
    private const val POLL_MS = 20_000L

    val share = LiveShare<Stroke>(::shapeOf, firstDocId = ((System.currentTimeMillis() / 1000) % 1_000_000).toInt() * 100)

    @Volatile private var pdf: File? = null
    /** The canvas showing the shared document, for moving its view from the PC. */
    @Volatile private var canvas: WeakReference<InkCanvasView>? = null
    @Volatile private var started = false
    private lateinit var appContext: Context
    private val json = Json { encodeDefaults = true }
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "live-http").apply { isDaemon = true } }
    private val renderLock = Any()
    /** Renderer for the current document id; reopened when pages change (new id). */
    private var renderer: Pair<Int, PdfRenderer>? = null

    fun start(context: Context) {
        if (started) return
        started = true
        appContext = context.applicationContext
        Thread({
            runCatching {
                val server = LocalServerSocket(SOCKET_NAME)
                Log.i(TAG, "live viewer: listening on localabstract:$SOCKET_NAME")
                while (true) {
                    val socket = server.accept()
                    pool.execute { handle(socket) }
                }
            }.onFailure { Log.w(TAG, "live viewer server stopped", it) }
        }, "live-accept").apply { isDaemon = true }.start()
    }

    // ---------------------------------------------------------------- what is shared

    /** A notebook/PDF was opened (or reopened after a page change). */
    fun openNotebook(title: String, file: File, pages: List<LiveShare.Page>, width: Float) {
        pdf = file
        share.open(title, "notebook", width, pages)
    }

    fun openSketch(title: String, pageWidth: Float) {
        pdf = null
        share.open(title, "sketch", pageWidth, emptyList())
    }

    fun close() {
        pdf = null
        canvas = null
        share.close()
    }

    /** Shares the canvas's current stroke list (call after every edit). */
    fun shareStrokes(v: InkCanvasView) = share.update(v.strokesSnapshot())

    /** Shares which part of the document the tablet shows. */
    fun shareViewport(v: InkCanvasView) {
        canvas = WeakReference(v)
        if (v.width == 0) return
        val vp = v.viewport
        share.setViewport(vp.toDocX(0f), vp.toDocY(0f), v.width / vp.scale, v.height / vp.scale)
    }

    private fun shapeOf(s: Stroke): StrokeShape {
        val argb = s.brush.colorIntArgb
        val polys = InkConvert.outlines(s).map { poly -> poly.map { (it * 10f).roundToInt() / 10f } }
        return StrokeShape("#%06x".format(argb and 0xFFFFFF), ((argb ushr 24) and 0xFF) / 255f, polys)
    }

    // ---------------------------------------------------------------- HTTP

    @Serializable
    private data class DocResponse(val doc: LiveShare.Doc?)

    private fun handle(socket: LocalSocket) {
        socket.use { s ->
            runCatching {
                val uid = s.peerCredentials.uid
                if (uid != SHELL_UID && uid != Process.myUid()) {
                    Log.w(TAG, "live viewer: refused connection from uid $uid")
                    return
                }
                val input = s.inputStream
                val out = s.outputStream
                val head = readHead(input) ?: return
                val parts = head.first().split(' ')
                if (parts.size < 2) return
                val headers = head.drop(1).filter { ':' in it }
                    .associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
                // Only pages served from localhost (not other web sites via DNS rebinding).
                val host = headers["host"]?.substringBeforeLast(':')
                if (host != "localhost" && host != "127.0.0.1") return respond(out, 403, "text/plain", "Forbidden".toByteArray())
                val target = parts[1]
                val path = target.substringBefore('?')
                val query = parseQuery(target.substringAfter('?', ""))
                when {
                    parts[0] == "GET" -> route(path, query, out)
                    // The custom header forces a CORS preflight, which other sites' pages cannot pass.
                    parts[0] == "POST" && path == "/api/show" && headers["x-inknotes"] == "1" -> show(query, out)
                    else -> respond(out, 405, "text/plain", "Method not allowed".toByteArray())
                }
            }.onFailure { Log.w(TAG, "live viewer request failed", it) }
        }
    }

    private fun route(path: String, q: Map<String, String>, out: OutputStream) {
        when (path) {
            "/", "/index.html" -> respond(out, 200, "text/html; charset=utf-8", appContext.assets.open("live/index.html").use { it.readBytes() })
            "/api/doc" -> respondJson(out, json.encodeToString(DocResponse.serializer(), DocResponse(share.currentDoc)))
            "/api/viewport" -> respondJson(out, share.viewport()?.let { json.encodeToString(LiveShare.Viewport.serializer(), it) } ?: "null")
            "/api/changes" -> {
                val doc = q["doc"]?.toIntOrNull() ?: return respond(out, 400, "text/plain", "doc?".toByteArray())
                val since = q["since"]?.toLongOrNull() ?: 0L
                val changes = share.changes(doc, since, POLL_MS)
                    ?: return respond(out, 410, "text/plain", "document closed".toByteArray())
                respondJson(out, json.encodeToString(LiveShare.Changes.serializer(), changes))
            }
            "/api/page" -> {
                val doc = q["doc"]?.toIntOrNull()
                val index = q["i"]?.toIntOrNull()
                val width = (q["w"]?.toIntOrNull() ?: 1600).coerceIn(200, 3200)
                val file = pdf
                if (doc == null || index == null || file == null || share.currentDoc?.id != doc) {
                    return respond(out, 404, "text/plain", "no such page".toByteArray())
                }
                val png = renderPage(doc, file, index, width) ?: return respond(out, 404, "text/plain", "no such page".toByteArray())
                // The document id changes whenever pages change, so the image can be cached.
                respond(out, 200, "image/png", png, cacheable = true)
            }
            else -> respond(out, 404, "text/plain", "not found".toByteArray())
        }
    }

    private fun show(q: Map<String, String>, out: OutputStream) {
        val doc = q["doc"]?.toIntOrNull()
        val r = listOf("x", "y", "w", "h").map { q[it]?.toFloatOrNull() }
        val v = canvas?.get()
        if (doc == null || r.any { it == null || !it.isFinite() } || v == null || share.currentDoc?.id != doc) {
            return respond(out, 404, "text/plain", "document closed".toByteArray())
        }
        v.post { if (share.currentDoc?.id == doc) v.showDocRect(r[0]!!, r[1]!!, r[2]!!, r[3]!!) }
        respondJson(out, "{}")
    }

    private fun renderPage(docId: Int, file: File, index: Int, width: Int): ByteArray? = synchronized(renderLock) {
        val r = renderer?.takeIf { it.first == docId }?.second ?: run {
            renderer?.second?.let { runCatching { it.close() } }
            val fresh = PdfRenderer(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY))
            renderer = docId to fresh
            fresh
        }
        if (index !in 0 until r.pageCount) return null
        r.openPage(index).use { page ->
            val height = (width.toFloat() * page.height / page.width).roundToInt()
            val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(Color.WHITE)
            page.render(bmp, null, Matrix().apply { setScale(width / page.width.toFloat(), height / page.height.toFloat()) }, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            val bytes = ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
            bmp.recycle()
            bytes
        }
    }

    /** Reads the request head; returns its lines (request line first). Request bodies are not used. */
    private fun readHead(input: InputStream): List<String>? {
        val head = StringBuilder()
        while (head.length < 16_384) {
            val b = input.read()
            if (b < 0) return null
            head.append(b.toChar())
            if (head.endsWith("\r\n\r\n") || head.endsWith("\n\n")) break
        }
        return head.lines().map { it.trim() }.filter { it.isNotEmpty() }.takeIf { it.isNotEmpty() }
    }

    private fun parseQuery(q: String): Map<String, String> =
        q.split('&').filter { it.contains('=') }.associate {
            URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('='), "UTF-8")
        }

    private fun respondJson(out: OutputStream, body: String) = respond(out, 200, "application/json; charset=utf-8", body.toByteArray())

    private fun respond(out: OutputStream, status: Int, type: String, body: ByteArray, cacheable: Boolean = false) {
        val reason = when (status) { 200 -> "OK"; 400 -> "Bad Request"; 403 -> "Forbidden"; 404 -> "Not Found"; 405 -> "Method Not Allowed"; 410 -> "Gone"; else -> "Error" }
        val head = buildString {
            append("HTTP/1.1 $status $reason\r\n")
            append("Content-Type: $type\r\n")
            append("Content-Length: ${body.size}\r\n")
            append(if (cacheable) "Cache-Control: max-age=3600\r\n" else "Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(head.toByteArray(Charsets.US_ASCII))
        out.write(body)
        out.flush()
    }
}
