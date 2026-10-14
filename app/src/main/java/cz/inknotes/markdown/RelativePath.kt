package cz.inknotes.markdown

import java.net.URLDecoder

/** Converts between vault paths and link targets relative to a note (always forward slashes). */
object RelativePath {

    /** Link from the note at [fromFile] to [target], e.g. `notes/a.md` -> `attachments/x.svg` = `../attachments/x.svg`. */
    fun relative(fromFile: String, target: String): String {
        val fromDir = segments(fromFile).dropLast(1)
        val to = segments(target)
        var common = 0
        while (common < fromDir.size && common < to.size - 1 && fromDir[common] == to[common]) common++
        return (List(fromDir.size - common) { ".." } + to.drop(common)).joinToString("/")
    }

    /**
     * Vault path a link in [fromFile] points to, or null for external links (`https:`, `data:`…)
     * and links that leave the vault. Percent-escapes are decoded; `?query` and `#fragment` dropped.
     * A leading `/` means the vault root (as VS Code does for the workspace root).
     */
    fun resolve(fromFile: String, link: String): String? {
        val raw = link.trim().removePrefix("<").removeSuffix(">")
        if (raw.isEmpty() || SCHEME.containsMatchIn(raw)) return null
        val withoutSuffix = raw.substringBefore('#').substringBefore('?')
        val decoded = runCatching { URLDecoder.decode(withoutSuffix.replace("+", "%2B"), "UTF-8") }.getOrElse { return null }
        val parts = if (decoded.startsWith("/")) ArrayList() else ArrayList(segments(fromFile).dropLast(1))
        for (seg in decoded.replace('\\', '/').split('/')) {
            when (seg) {
                "", "." -> Unit
                ".." -> if (parts.isEmpty()) return null else parts.removeAt(parts.lastIndex)
                else -> parts += seg
            }
        }
        return parts.joinToString("/").ifEmpty { null }
    }

    private fun segments(path: String) = path.split('/').filter { it.isNotEmpty() }

    private val SCHEME = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:")
}
