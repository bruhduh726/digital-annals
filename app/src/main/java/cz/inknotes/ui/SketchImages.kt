package cz.inknotes.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.ink.strokes.Stroke
import cz.inknotes.canvas.InkConvert
import cz.inknotes.svg.SvgReader
import cz.inknotes.svg.SvgWriter
import cz.inknotes.vault.VaultFs

/** An image referenced from a note, ready to draw in the preview. */
sealed interface NoteImage {
    /** InkNotes sketch: strokes plus the SVG's viewBox in document units. */
    class Sketch(val strokes: List<Stroke>, val box: SvgWriter.Box) : NoteImage

    class Picture(val bitmap: Bitmap) : NoteImage

    /** Missing file or a format the preview can't draw (e.g. an SVG from another app). */
    class Unavailable(val reason: String) : NoteImage
}

/** Loads note images from the vault; cached by path and file stamp, so edited sketches refresh. */
class NoteImages(private val fs: VaultFs) {
    private val cache = LruCache<String, NoteImage>(64)

    /** Blocking; call off the main thread. */
    fun load(path: String): NoteImage {
        val stamp = fs.stat(path) ?: return NoteImage.Unavailable("Not found: $path")
        val key = "$path|${stamp.mtime}|${stamp.size}"
        cache.get(key)?.let { return it }
        val image = runCatching { decode(path) }.getOrElse { NoteImage.Unavailable(it.message ?: "Cannot read $path") }
        cache.put(key, image)
        return image
    }

    private fun decode(path: String): NoteImage {
        val bytes = fs.readBytes(path)
        return when (path.substringAfterLast('.').lowercase()) {
            "svg" -> {
                val data = SvgReader.read(String(bytes, Charsets.UTF_8))
                    ?: return NoteImage.Unavailable("SVG not made by Digital Annals (open it on the PC)")
                val strokes = data.strokes.map(InkConvert::fromModel)
                NoteImage.Sketch(strokes, SvgWriter.viewBox(strokes.map(InkConvert::outlines)))
            }
            "png", "jpg", "jpeg", "gif", "webp", "bmp" -> {
                // Downsample large photos; the preview never needs more than ~2000 px.
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                var sample = 1
                while (bounds.outWidth / sample > 2048) sample *= 2
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
                    ?: return NoteImage.Unavailable("Cannot decode $path")
                NoteImage.Picture(bmp)
            }
            else -> NoteImage.Unavailable("Unsupported image: ${path.substringAfterLast('/')}")
        }
    }
}
