package cz.inknotes.markdown

/** Text edits for inserting embeds into Markdown. Text uses `\n` line endings (see [TextCodec]). */
object MdInserter {

    data class Edit(val text: String, val cursor: Int)

    /**
     * Inserts [block] at [cursor] on a line of its own: a line break is added before it when the
     * cursor is mid-line and after it when text follows. The cursor ends up after the block.
     */
    fun insertBlock(text: String, cursor: Int, block: String): Edit {
        val at = cursor.coerceIn(0, text.length)
        val before = text.substring(0, at)
        val after = text.substring(at)
        val prefix = if (before.isEmpty() || before.endsWith("\n")) "" else "\n"
        val suffix = if (after.isEmpty() || after.startsWith("\n")) "" else "\n"
        val inserted = prefix + block + suffix
        val newText = before + inserted + after
        // Place the cursor at the start of the line after the block.
        var newCursor = before.length + prefix.length + block.length
        if (newCursor < newText.length && newText[newCursor] == '\n') newCursor++
        return Edit(newText, newCursor)
    }

    /**
     * Appends [block] as its own paragraph at the end of the section under [heading] (before the
     * next heading of the same or a higher level), or at the end of the text when [heading] is null.
     */
    fun appendToSection(text: String, heading: HeadingParser.Heading?, block: String): Edit {
        val end = if (heading == null) text.length else HeadingParser.sectionEnd(text, heading)
        var contentEnd = end
        while (contentEnd > 0 && text[contentEnd - 1] == '\n') contentEnd--
        val before = text.substring(0, contentEnd)
        val after = text.substring(end)
        val sep = if (before.isEmpty()) "" else "\n\n"
        val tail = if (after.isEmpty()) "\n" else "\n\n"
        val newText = before + sep + block + tail + after
        return Edit(newText, before.length + sep.length + block.length)
    }
}

/** ATX headings (`#` … `######`) outside fenced code blocks. */
object HeadingParser {

    data class Heading(val level: Int, val title: String, val line: Int, val start: Int)

    private val ATX = Regex("^ {0,3}(#{1,6})(?:[ \\t]+(.*?))?[ \\t#]*$")
    private val FENCE = Regex("^ {0,3}(`{3,}|~{3,})")

    fun parse(text: String): List<Heading> {
        val result = ArrayList<Heading>()
        var fence: String? = null
        var offset = 0
        for ((i, line) in text.split('\n').withIndex()) {
            val f = FENCE.find(line)?.groupValues?.get(1)
            when {
                fence != null -> if (f != null && f[0] == fence[0] && f.length >= fence.length) fence = null
                f != null -> fence = f
                else -> ATX.matchEntire(line)?.let { m ->
                    result += Heading(m.groupValues[1].length, m.groupValues[2].trim(), i, offset)
                }
            }
            offset += line.length + 1
        }
        return result
    }

    /** Offset where [heading]'s section ends: the next heading of level <= its level, or text end. */
    fun sectionEnd(text: String, heading: Heading): Int =
        parse(text).firstOrNull { it.start > heading.start && it.level <= heading.level }?.start ?: text.length
}
