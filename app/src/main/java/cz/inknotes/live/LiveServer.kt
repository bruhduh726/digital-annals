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
import cz.inknotes.canvas.PlacedImage
import cz.inknotes.ui.ImageInsert
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.EOFException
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
 * Optionally the same server is also reachable on the Wi-Fi network ([LiveNetwork]), where every
 * request except the page itself and `POST /api/pair?code=` needs a paired browser's token.
 *
 * Routes: `/` viewer page, `/api/doc`, `/api/changes?doc=&since=` (long poll),
 * `/api/viewport`, `/api/page?doc=&i=&w=` (PDF page as PNG, without annotations),
 * `/api/images?doc=` (placed images' positions) and `/api/imagedata?doc=&id=` (one image's JPEG),
 * `POST /api/show?doc=&x=&y=&w=&h=` which moves the tablet's view (dragging its frame on the PC),
 * and `POST /api/image?doc=&x=&y=` (body: raw image bytes) which drops an image onto the document
 * at that document-space point, from a file dragged onto the viewer page.
 */
object LiveServer {

    const val SOCKET_NAME = "inknotes-live"
    private const val TAG = "InkNotes"
    private const val SHELL_UID = 2000
    private const val POLL_MS = 20_000L
    /** Generous cap on an uploaded image's size; [ImageInsert] downscales it anyway. */
    private const val MAX_IMAGE_BYTES = 25_000_000
    private const val TOKEN_COOKIE = "da_token"
    private const val WRONG_CODE_DELAY_MS = 1_000L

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
    private val imageLock = Object()
    private var sharedImages: List<PlacedImage> = emptyList()
    private var imagesVersion = 0L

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
        resetImages()
        share.open(title, "notebook", width, pages)
    }

    fun openSketch(title: String, pageWidth: Float) {
        pdf = null
        resetImages()
        share.open(title, "sketch", pageWidth, emptyList())
    }

    fun close() {
        pdf = null
        canvas = null
        resetImages()
        share.close()
        // Don't keep the closed note's file and parsed document open until the next one.
        synchronized(renderLock) {
            renderer?.second?.let { runCatching { it.close() } }
            renderer = null
        }
    }

    /** Shares the canvas's current stroke list (call after every edit). */
    fun shareStrokes(v: InkCanvasView) = share.update(v.strokesSnapshot())

    /**
     * Shares the placed images (call after every edit). They are sent separately from the page
     * PNGs because PdfRenderer's display mode does not draw annotations, which is how they're stored.
     */
    fun shareImages(v: InkCanvasView) {
        val list = v.imagesSnapshot()
        synchronized(imageLock) {
            if (list.size == sharedImages.size && list.indices.all { list[it] === sharedImages[it] }) return
            sharedImages = list
            imagesVersion++
            imageLock.notifyAll()
        }
    }

    private fun resetImages() = synchronized(imageLock) { sharedImages = emptyList(); imagesVersion++; imageLock.notifyAll() }

    /** Stable across move/resize/rotate: those create a new PlacedImage but keep the same bytes. */
    private fun imageId(img: PlacedImage) = System.identityHashCode(img.jpeg)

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

    @Serializable
    private data class ImageInfo(val id: Int, val x: Float, val y: Float, val w: Float, val h: Float, val r: Float)

    @Serializable
    private data class ImagesResponse(val version: Long, val images: List<ImageInfo>)

    private fun handle(socket: LocalSocket) {
        socket.use { s ->
            runCatching {
                val uid = s.peerCredentials.uid
                if (uid != SHELL_UID && uid != Process.myUid()) {
                    Log.w(TAG, "live viewer: refused connection from uid $uid")
                    return
                }
                serve(s.inputStream, s.outputStream, null)
            }.onFailure { Log.w(TAG, "live viewer request failed", it) }
        }
    }

    /** A request from the Wi-Fi network; [host] is the "ip:port" the server listens on. */
    internal fun handleNetwork(input: InputStream, out: OutputStream, host: String, pairing: LivePairing) {
        runCatching { serve(input, out, NetworkPeer(host, pairing)) }
            .onFailure { Log.w(TAG, "live viewer network request failed: $it") }
    }

    private class NetworkPeer(val host: String, val pairing: LivePairing)

    /** One request; [network] is null for the adb socket (already trusted by its uid). */
    private fun serve(input: InputStream, out: OutputStream, network: NetworkPeer?) {
        val head = readHead(input) ?: return
        val parts = head.first().split(' ')
        if (parts.size < 2) return
        val headers = head.drop(1).filter { ':' in it }
            .associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
        // Only pages served from this server's own address (not other web sites via DNS rebinding).
        if (network == null) {
            val host = headers["host"]?.substringBeforeLast(':')
            if (host != "localhost" && host != "127.0.0.1") return respond(out, 403, "text/plain", "Forbidden".toByteArray())
        } else if (headers["host"] != network.host) {
            return respond(out, 403, "text/plain", "Forbidden".toByteArray())
        }
        val target = parts[1]
        val path = target.substringBefore('?')
        val query = parseQuery(target.substringAfter('?', ""))
        if (network != null && !(parts[0] == "GET" && (path == "/" || path == "/index.html"))) {
            if (parts[0] == "POST" && path == "/api/pair" && headers["x-inknotes"] == "1") return pair(query, network.pairing, out)
            val token = cookie(headers["cookie"], TOKEN_COOKIE)
            if (!network.pairing.isPaired(token)) return respond(out, 401, "application/json; charset=utf-8", "{\"pair\":true}".toByteArray())
        }
        when {
            parts[0] == "GET" -> route(path, query, out)
            // The custom header forces a CORS preflight, which other sites' pages cannot pass.
            parts[0] == "POST" && path == "/api/show" && headers["x-inknotes"] == "1" -> show(query, out)
            parts[0] == "POST" && path == "/api/image" && headers["x-inknotes"] == "1" -> {
                val length = headers["content-length"]?.toIntOrNull()
                if (length == null || length !in 1..MAX_IMAGE_BYTES) {
                    return respond(out, 400, "text/plain", "bad length".toByteArray())
                }
                addImage(query, readExactly(input, length), out)
            }
            else -> respond(out, 405, "text/plain", "Method not allowed".toByteArray())
        }
    }

    /** Pairs a browser that sent the code shown on the tablet: the token goes into a cookie. */
    private fun pair(q: Map<String, String>, pairing: LivePairing, out: OutputStream) {
        val token = pairing.pair(q["code"].orEmpty())
        LiveNetwork.pairingChanged()
        if (token == null) {
            Thread.sleep(WRONG_CODE_DELAY_MS) // slows down guessing (pairing locks after a few anyway)
            val locked = pairing.code == null
            return respond(out, 403, "application/json; charset=utf-8", "{\"ok\":false,\"locked\":$locked}".toByteArray())
        }
        respond(
            out, 200, "application/json; charset=utf-8", "{\"ok\":true}".toByteArray(),
            extraHeaders = listOf("Set-Cookie: $TOKEN_COOKIE=$token; Path=/; Max-Age=31536000; HttpOnly; SameSite=Strict"),
        )
    }

    private fun cookie(header: String?, name: String): String? =
        header?.split(';')?.map { it.trim() }?.firstOrNull { it.startsWith("$name=") }?.substringAfter('=')

    private fun route(path: String, q: Map<String, String>, out: OutputStream) {
        when (path) {
            "/", "/index.html" -> respond(out, 200, "text/html; charset=utf-8", appContext.assets.open("live/index.html").use { it.readBytes() })
            // With `wait`, `since` (the viewer's long polls) these answer only once something
            // changed, so an idle viewer costs the tablet one request per POLL_MS, not several a second.
            "/api/doc" -> {
                val doc = if (q["wait"] != null) share.awaitDoc(POLL_MS) else share.currentDoc
                respondJson(out, json.encodeToString(DocResponse.serializer(), DocResponse(doc)))
            }
            "/api/viewport" -> {
                val since = q["since"]?.toLongOrNull()
                if (since == null) {
                    respondJson(out, share.viewport()?.let { json.encodeToString(LiveShare.Viewport.serializer(), it) } ?: "null")
                } else {
                    val (seq, v) = share.viewport(since, POLL_MS)
                    respondJson(out, "{\"seq\":$seq,\"viewport\":${v?.let { json.encodeToString(LiveShare.Viewport.serializer(), it) } ?: "null"}}")
                }
            }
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
            "/api/images" -> {
                val doc = q["doc"]?.toIntOrNull()
                if (doc == null || share.currentDoc?.id != doc) return respond(out, 404, "text/plain", "document closed".toByteArray())
                val since = q["since"]?.toLongOrNull() ?: Long.MIN_VALUE
                val (version, list) = synchronized(imageLock) {
                    val deadline = System.currentTimeMillis() + POLL_MS
                    while (imagesVersion <= since && share.currentDoc?.id == doc) {
                        val left = deadline - System.currentTimeMillis()
                        if (left <= 0) break
                        imageLock.wait(left)
                    }
                    imagesVersion to sharedImages
                }
                if (share.currentDoc?.id != doc) return respond(out, 404, "text/plain", "document closed".toByteArray())
                val items = list.map { ImageInfo(imageId(it), it.x, it.y, it.width, it.height, it.rotation) }
                respondJson(out, json.encodeToString(ImagesResponse.serializer(), ImagesResponse(version, items)))
            }
            "/api/imagedata" -> {
                val doc = q["doc"]?.toIntOrNull()
                val id = q["id"]?.toIntOrNull()
                val img = synchronized(imageLock) { sharedImages.firstOrNull { imageId(it) == id } }
                if (doc == null || share.currentDoc?.id != doc || img == null) return respond(out, 404, "text/plain", "no such image".toByteArray())
                // The bytes behind an id never change, so the browser may keep them.
                respond(out, 200, "image/jpeg", img.jpeg, cacheable = true)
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

    /** Drops an uploaded image onto the document, centred at the dropped document-space point. */
    private fun addImage(q: Map<String, String>, body: ByteArray, out: OutputStream) {
        val doc = q["doc"]?.toIntOrNull()
        val x = q["x"]?.toFloatOrNull()
        val y = q["y"]?.toFloatOrNull()
        val v = canvas?.get()
        val current = share.currentDoc
        if (doc == null || x == null || y == null || !x.isFinite() || !y.isFinite() || v == null || current == null || current.id != doc) {
            return respond(out, 404, "text/plain", "document closed".toByteArray())
        }
        // Images are only persisted for PDF notebooks; a sketch would show it live, then silently
        // lose it on reload (SVG saves don't carry PlacedImages).
        if (current.kind != "notebook") return respond(out, 400, "text/plain", "not a notebook".toByteArray())
        val loaded = runCatching { ImageInsert.load(body) }
            .getOrElse { return respond(out, 400, "text/plain", "bad image".toByteArray()) }
        // Same default size convention as the on-tablet photo picker: a third of the page width.
        val width = current.pageWidth / 3f
        val height = width * loaded.bitmap.height / loaded.bitmap.width
        // Clamp the drop point onto the nearest page: a page's PDF crop box clips anything outside
        // it, so a drop that lands in the viewer's off-page margin (or the gap between pages) would
        // otherwise save invisibly and silently never appear once the document is reopened.
        val page = current.pages.minByOrNull {
            when {
                y < it.top -> it.top - y
                y > it.top + it.height -> y - (it.top + it.height)
                else -> 0f
            }
        }
        val (cx, cy) = if (page != null) {
            val minX = width / 2f
            val maxX = (page.width - width / 2f).coerceAtLeast(minX)
            val minY = page.top + height / 2f
            val maxY = (page.top + page.height - height / 2f).coerceAtLeast(minY)
            x.coerceIn(minX, maxX) to y.coerceIn(minY, maxY)
        } else {
            x to y
        }
        v.post {
            if (share.currentDoc?.id == doc) {
                v.addImage(PlacedImage(loaded.bitmap, loaded.jpeg, cx - width / 2f, cy - height / 2f, width, height))
            }
        }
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

    /** Reads exactly [length] bytes (a POST body), throwing if the connection ends early. */
    private fun readExactly(input: InputStream, length: Int): ByteArray {
        val buf = ByteArray(length)
        var off = 0
        while (off < length) {
            val n = input.read(buf, off, length - off)
            if (n < 0) throw EOFException("connection closed after $off/$length bytes")
            off += n
        }
        return buf
    }

    private fun parseQuery(q: String): Map<String, String> =
        q.split('&').filter { it.contains('=') }.associate {
            URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('='), "UTF-8")
        }

    private fun respondJson(out: OutputStream, body: String) = respond(out, 200, "application/json; charset=utf-8", body.toByteArray())

    private fun respond(out: OutputStream, status: Int, type: String, body: ByteArray, cacheable: Boolean = false, extraHeaders: List<String> = emptyList()) {
        val reason = when (status) { 200 -> "OK"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 403 -> "Forbidden"; 404 -> "Not Found"; 405 -> "Method Not Allowed"; 410 -> "Gone"; else -> "Error" }
        val head = buildString {
            append("HTTP/1.1 $status $reason\r\n")
            for (h in extraHeaders) append(h).append("\r\n")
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
