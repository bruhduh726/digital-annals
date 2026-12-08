package cz.inknotes.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * The snippet clipboard: a region cut out of a notebook (PDF page, images and ink, flattened to
 * one JPEG) waiting to be pasted into a notebook as a placed image. [width] and [height] are its
 * size in PDF points, so it pastes at the size it had. Kept in app storage, so it survives
 * closing the app.
 */
object Snippets {

    class Snippet(val image: ImageInsert.Loaded, val width: Float, val height: Float)

    /** The copied snippet, or null; observable from Compose. */
    var current by mutableStateOf<Snippet?>(null)
        private set

    private var loaded = false

    /** Restores the snippet copied in an earlier session (cheap after the first call). */
    fun load(context: Context) {
        if (loaded) return
        loaded = true
        runCatching {
            val size = sizeFile(context).readText().trim().split(' ').map { it.toFloat() }
            val jpeg = imageFile(context).readBytes()
            val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return
            current = Snippet(ImageInsert.Loaded(bitmap, jpeg), size[0], size[1])
        }
    }

    /** Copies [bitmap] (opaque) as the snippet; [width] x [height] in points. Call off the main thread. */
    fun copy(context: Context, bitmap: Bitmap, width: Float, height: Float): Snippet {
        val jpeg = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }.toByteArray()
        val dir = imageFile(context).parentFile!!
        dir.mkdirs()
        imageFile(context).writeBytes(jpeg)
        sizeFile(context).writeText("$width $height")
        return Snippet(ImageInsert.Loaded(bitmap, jpeg), width, height).also { current = it; loaded = true }
    }

    private fun imageFile(context: Context) = File(context.filesDir, "snippet/snippet.jpg")
    private fun sizeFile(context: Context) = File(context.filesDir, "snippet/size.txt")

    private const val JPEG_QUALITY = 92
}
