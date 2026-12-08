package cz.inknotes.vault

import cz.inknotes.model.InkStroke
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlin.math.roundToInt

/**
 * Rescue copies of unsaved writing. When saving a document fails, everything on the canvas is
 * written here (outside the vault, in the app's private storage), and the next time the document
 * is opened the strokes are offered back. One copy per document; a later failure replaces it with
 * the newer, complete stroke list. Pure Kotlin.
 */
class Recovery(private val dir: File) {

    /** A stroke with the page it belongs to, in that page's units (sketches: page 0, document units). */
    @Serializable
    data class PageStroke(val page: Int, val stroke: InkStroke)

    @Serializable
    data class Copy(
        /** Vault path of the document, or [NEW_SKETCH]. */
        val path: String,
        val savedAt: Long,
        val strokes: List<PageStroke>,
    )

    private val json = Json { ignoreUnknownKeys = true }

    fun write(copy: Copy) {
        dir.mkdirs()
        val target = fileFor(copy.path)
        val tmp = File(dir, target.name + ".tmp")
        tmp.bufferedWriter().use { it.write(json.encodeToString(Copy.serializer(), copy)) }
        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    fun find(path: String): Copy? = fileFor(path).takeIf { it.isFile }?.let { f ->
        runCatching { json.decodeFromString(Copy.serializer(), f.readText()) }.getOrNull()?.takeIf { it.path == path }
    }

    fun delete(path: String) {
        fileFor(path).delete()
    }

    /** Documents that have a copy. */
    fun paths(): List<String> = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }.orEmpty().mapNotNull { f ->
        runCatching { json.decodeFromString(Copy.serializer(), f.readText()).path }.getOrNull()
    }

    /** Re-keys the copy of [from] to [to] (the document moved); the new copy is written before the old one goes. */
    fun move(from: String, to: String) {
        if (from == to) return
        val copy = find(from) ?: return
        write(copy.copy(path = to))
        delete(from)
    }

    private fun fileFor(path: String): File {
        val hash = MessageDigest.getInstance("SHA-256").digest(path.toByteArray()).take(12).joinToString("") { "%02x".format(it) }
        return File(dir, "$hash.json")
    }

    companion object {
        const val NEW_SKETCH = "(new sketch)"

        /**
         * The rescued strokes that are not among [existingKeys] (see [key]), so restoring never
         * duplicates what was saved before the failure.
         */
        fun missing(rescued: List<PageStroke>, existingKeys: List<String>): List<PageStroke> {
            val have = HashMap<String, Int>()
            for (k in existingKeys) have.merge(k, 1, Int::plus)
            return rescued.filter { s ->
                val k = key(s)
                val n = have[k] ?: 0
                if (n > 0) { have[k] = n - 1; false } else true
            }
        }

        fun key(s: PageStroke): String {
            val st = s.stroke
            val last = st.size - 1
            return if (st.size == 0) key(s.page, st.brush.color, 0, 0f, 0f, 0f, 0f)
            else key(s.page, st.brush.color, st.size, st.x[0], st.y[0], st.x[last], st.y[last])
        }

        /**
         * Identifies a stroke by page, colour, point count and first and last point (to 0.1 unit),
         * which survives the float round trip through files.
         */
        fun key(page: Int, color: String, size: Int, x0: Float, y0: Float, x1: Float, y1: Float): String {
            fun r(v: Float) = (v * 10f).roundToInt()
            return if (size == 0) "$page|$color|0" else "$page|$color|$size|${r(x0)},${r(y0)}|${r(x1)},${r(y1)}"
        }
    }
}
