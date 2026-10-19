package cz.inknotes.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.math.roundToInt

/**
 * Loads a user-picked image for insertion into a notebook: downscaled to a sane size, rotated
 * upright per its EXIF orientation, flattened onto white (JPEG has no transparency) and re-encoded
 * as JPEG once. Those bytes are then embedded as-is and never recompressed again (see [PdfImage]).
 */
object ImageInsert {
    /** Longest side after downscaling: plenty sharp on the tablet, keeps the file size reasonable. */
    const val MAX_DIMENSION = 2000
    private const val JPEG_QUALITY = 90

    class Loaded(val bitmap: Bitmap, val jpeg: ByteArray)

    fun load(context: Context, uri: Uri): Loaded {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val opened = resolver.openInputStream(uri) ?: throw IOException("Cannot open the image")
        // decodeStream always returns null with inJustDecodeBounds; only bounds are read here.
        opened.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("Not a readable image")

        var sample = 1
        while (bounds.outWidth / (sample * 2) >= MAX_DIMENSION && bounds.outHeight / (sample * 2) >= MAX_DIMENSION) sample *= 2
        var bitmap = resolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: throw IOException("Cannot decode the image")

        val rotation = runCatching {
            resolver.openInputStream(uri)?.use { stream ->
                when (ExifInterface(stream).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
            } ?: 0f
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
