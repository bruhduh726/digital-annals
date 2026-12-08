package cz.inknotes.markdown

import org.commonmark.node.AbstractVisitor
import org.commonmark.node.Image

/** Images a note shows, so a note downloaded on demand can bring them along. */
object NoteEmbeds {
    private val IMAGE_EXTENSIONS = setOf("svg", "png", "jpg", "jpeg", "gif", "webp", "bmp")

    /** Vault paths of the images embedded in [markdown] (the note at [notePath]) that the preview can draw. */
    fun imagePaths(notePath: String, markdown: String): List<String> {
        val out = LinkedHashSet<String>()
        MarkdownParser.parse(markdown).accept(object : AbstractVisitor() {
            override fun visit(image: Image) {
                val path = RelativePath.resolve(notePath, image.destination)
                if (path != null && path.substringAfterLast('.').lowercase() in IMAGE_EXTENSIONS) out += path
                visitChildren(image)
            }
        })
        return out.toList()
    }
}
