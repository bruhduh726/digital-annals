package cz.inknotes.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.math.roundToInt

/**
 * Loads a picked or uploaded image for insertion into a notebook: downscaled to a sane size,
 * rotated upright per its EXIF orientation, flattened onto white (JPEG has no transparency) and
 * re-encoded as JPEG once. Those bytes are then embedded as-is and never recompressed again (see
 * [PdfImage]).
 */
object ImageInsert {
    /** Longest side after downscaling: plenty sharp on the tablet, keeps the file size reasonable. */
    const val MAX_DIMENSION = 2000
    private const val JPEG_QUALITY = 90

    class Loaded(val bitmap: Bitmap, val jpeg: ByteArray)

    /** From the system photo picker. */
    fun load(context: Context, uri: Uri): Loaded {
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw IOException("Cannot open the image")
        return load(bytes)
    }

    /** From raw image bytes, e.g. a file dropped on the PC live viewer. */
    fun load(bytes: ByteArray): Loaded {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("Not a readable image")

        var sample = 1
        while (bounds.outWidth / (sample * 2) >= MAX_DIMENSION && bounds.outHeight / (sample * 2) >= MAX_DIMENSION) sample *= 2
        var bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: throw IOException("Cannot decode the image")

        val rotation = runCatching {
            when (ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
        }.getOrDefault(0f)
        if (rotation != 0f) {
            val m = Matrix().apply { postRotate(rotation) }
            bitmap = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, m, true)
        }

        val scale = MAX_DIMENSION.toFloat() / maxOf(bitmap.width, bitmap.height)
        if (scale < 1f) {
            bitmap = Bitmap.createScaledBitmap(
                bitmap, (bitmap.width * scale).roundToInt().coerceAtLeast(1), (bitmap.height * scale).roundToInt().coerceAtLeast(1), true,
            )
        }

        // Flatten onto white: a JPEG has no alpha channel, and this avoids a black background
        // for images with transparency (PNG icons, screenshots, scanned pages with a cutout, ...).
        val flat = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
        Canvas(flat).apply { drawColor(Color.WHITE); drawBitmap(bitmap, 0f, 0f, null) }
        val out = ByteArrayOutputStream()
        flat.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
        return Loaded(flat, out.toByteArray())
    }
}
