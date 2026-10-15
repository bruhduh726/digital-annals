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

    private fun fileFor(path: String): File {
        val hash = MessageDigest.getInstance("SHA-256").digest(path.toByteArray()).take(12).joinToString("") { "%02x".format(it) }
        return File(dir, "$hash.json")
    }

    companion object {
        const val NEW_SKETCH = "(new sketch)"

        /**
         * The rescued strokes that [existing] does not already contain, so restoring never
         * duplicates what was saved before the failure. Strokes match by page, colour, point count
         * and first and last point (to 0.1 unit), which survives the float round trip through files.
         */
        fun missing(rescued: List<PageStroke>, existing: List<PageStroke>): List<PageStroke> {
            val have = HashMap<String, Int>()
            for (s in existing) have.merge(key(s), 1, Int::plus)
            return rescued.filter { s ->
                val k = key(s)
                val n = have[k] ?: 0
                if (n > 0) { have[k] = n - 1; false } else true
            }
        }

        private fun key(s: PageStroke): String {
            val st = s.stroke
            fun r(v: Float) = (v * 10f).roundToInt()
            val last = st.size - 1
            return if (st.size == 0) "${s.page}|${st.brush.color}|0"
            else "${s.page}|${st.brush.color}|${st.size}|${r(st.x[0])},${r(st.y[0])}|${r(st.x[last])},${r(st.y[last])}"
        }
    }
}
