package cz.inknotes.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation

/**
 * Light Markdown highlighting for the editor (headings, code, embeds) plus find-in-note matches.
 * Only styles are added, so offsets map one to one.
 */
class MarkdownHighlight(private val query: String, private val currentMatch: Int) : VisualTransformation {

    override fun filter(text: AnnotatedString): TransformedText {
        val s = text.text
        val b = AnnotatedString.Builder(s)
        var offset = 0
        var inFence = false
        for (line in s.split('\n')) {
            val end = offset + line.length
            val fence = FENCE.containsMatchIn(line)
            when {
                fence || inFence -> b.addStyle(CODE, offset, end)
                HEADING.containsMatchIn(line) -> b.addStyle(HEADING_STYLE, offset, end)
                else -> {
                    for (m in INLINE_CODE.findAll(line)) b.addStyle(CODE, offset + m.range.first, offset + m.range.last + 1)
                    for (m in EMBED.findAll(line)) b.addStyle(EMBED_STYLE, offset + m.range.first, offset + m.range.last + 1)
                }
            }
            if (fence) inFence = !inFence
            offset = end + 1
        }
        if (query.isNotEmpty()) {
            for ((i, start) in findAll(s, query).withIndex()) {
                b.addStyle(if (i == currentMatch) CURRENT_MATCH else MATCH, start, start + query.length)
            }
        }
        return TransformedText(b.toAnnotatedString(), OffsetMapping.Identity)
    }

    override fun equals(other: Any?) = other is MarkdownHighlight && other.query == query && other.currentMatch == currentMatch
    override fun hashCode() = query.hashCode() * 31 + currentMatch

    companion object {
        private val FENCE = Regex("^ {0,3}(```|~~~)")
        private val HEADING = Regex("^ {0,3}#{1,6}(\\s|$)")
        private val INLINE_CODE = Regex("`[^`\n]+`")
        private val EMBED = Regex("!\\[[^\\]\n]*]\\([^)\n]*\\)")
        private val HEADING_STYLE = SpanStyle(fontWeight = FontWeight.Bold, color = Color(0xFF0B57D0))
        private val CODE = SpanStyle(fontFamily = FontFamily.Monospace, background = Color(0xFFF0F2F5), color = Color(0xFF444C56))
        private val EMBED_STYLE = SpanStyle(color = Color(0xFF00796B))
        private val MATCH = SpanStyle(background = Color(0xFFFFF59D))
        private val CURRENT_MATCH = SpanStyle(background = Color(0xFFFFB74D))

        /** Case-insensitive match start offsets. */
        fun findAll(text: String, query: String): List<Int> {
            if (query.isEmpty()) return emptyList()
            val result = ArrayList<Int>()
            var i = text.indexOf(query, ignoreCase = true)
            while (i >= 0) {
                result += i
                i = text.indexOf(query, i + query.length.coerceAtLeast(1), ignoreCase = true)
            }
            return result
        }
    }
}
