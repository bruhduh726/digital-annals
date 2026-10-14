package cz.inknotes.markdown

/** Markdown image embeds in the form VS Code's preview renders: `![](relative/path.svg)`. */
object EmbedFormatter {

    /** Standard Markdown image embed with a URL-encoded relative path. */
    fun markdownImage(relativePath: String, alt: String = ""): String = "![$alt](${encodePath(relativePath)})"

    /** Encodes characters that would break a Markdown link target; keeps `/` separators. */
    fun encodePath(path: String): String {
        val sb = StringBuilder(path.length + 8)
        for (ch in path.replace('\\', '/')) {
            when (ch) {
                ' ' -> sb.append("%20")
                '(' -> sb.append("%28")
                ')' -> sb.append("%29")
                '<' -> sb.append("%3C")
                '>' -> sb.append("%3E")
                '#' -> sb.append("%23")
                '%' -> sb.append("%25")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }
}
