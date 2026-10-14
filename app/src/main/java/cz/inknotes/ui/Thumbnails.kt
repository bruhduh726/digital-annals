package cz.inknotes.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.util.LruCache
import androidx.ink.rendering.android.canvas.CanvasStrokeRenderer
import cz.inknotes.canvas.InkConvert
import cz.inknotes.svg.SvgReader
import cz.inknotes.vault.VaultEntry
import cz.inknotes.vault.VaultFs
import java.io.File
import java.security.MessageDigest

/**
 * Sketch thumbnails, cached in memory and as PNGs in app-private cache storage
 * (never in the vault). Keyed by path, mtime and size, so edits from sync refresh them.
 */
class Thumbnails(context: Context) {
    private val dir = File(context.cacheDir, "thumbnails").apply { mkdirs() }
    private val memory = object : LruCache<String, Bitmap>(32 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val renderer by lazy { CanvasStrokeRenderer.create() }

    /** Blocking; call off the main thread. Null for SVGs without InkNotes data. */
    fun load(fs: VaultFs, entry: VaultEntry): Bitmap? {
        val key = key(entry)
        memory.get(key)?.let { return it }
        val file = File(dir, "$key.png")
        val bitmap = if (file.exists()) BitmapFactory.decodeFile(file.path) else render(fs, entry)?.also { bmp ->
            runCatching { file.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        }
        bitmap?.let { memory.put(key, it) }
        return bitmap
    }

    private fun render(fs: VaultFs, entry: VaultEntry): Bitmap? {
        val data = runCatching { SvgReader.read(String(fs.readBytes(entry.path), Charsets.UTF_8)) }.getOrNull() ?: return null
        val strokes = data.strokes.map(InkConvert::fromModel)
        val bmp = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.WHITE)
        if (strokes.isEmpty()) return bmp
        var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
        for (s in strokes) {
            val b = s.shape.computeBoundingBox() ?: continue
            minX = minOf(minX, b.xMin); minY = minOf(minY, b.yMin)
            maxX = maxOf(maxX, b.xMax); maxY = maxOf(maxY, b.yMax)
        }
        val pad = 8f
        val scale = minOf((WIDTH - 2 * pad) / (maxX - minX).coerceAtLeast(1f), (HEIGHT - 2 * pad) / (maxY - minY).coerceAtLeast(1f))
        val m = Matrix().apply {
            setTranslate(-minX, -minY)
            postScale(scale, scale)
            postTranslate(
                (WIDTH - (maxX - minX) * scale) / 2f,
                // Top-align tall content so the beginning of the sketch is visible.
                if ((maxY - minY) * scale < HEIGHT - 2 * pad) (HEIGHT - (maxY - minY) * scale) / 2f else pad,
            )
        }
        canvas.concat(m)
        for (s in strokes) renderer.draw(canvas, s, m)
        return bmp
    }

    private fun key(entry: VaultEntry): String {
        val digest = MessageDigest.getInstance("SHA-1").digest("${entry.path}|${entry.stamp.mtime}|${entry.stamp.size}".toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val WIDTH = 400
        const val HEIGHT = 300
    }
}
