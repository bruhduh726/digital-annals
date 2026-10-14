package cz.inknotes.markdown

import cz.inknotes.vault.DocumentStore
import cz.inknotes.vault.FileVaultFs
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class MarkdownTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // ---------------------------------------------------------------- relative paths

    @Test
    fun relativePaths() {
        assertEquals("attachments/ink/a.svg", RelativePath.relative("note.md", "attachments/ink/a.svg"))
        assertEquals("../attachments/ink/a.svg", RelativePath.relative("PhD/note.md", "attachments/ink/a.svg"))
        assertEquals("../../attachments/ink/a.svg", RelativePath.relative("PhD/ch1/note.md", "attachments/ink/a.svg"))
        assertEquals("ink/a.svg", RelativePath.relative("PhD/note.md", "PhD/ink/a.svg"))
        assertEquals("../ink/a.svg", RelativePath.relative("PhD/notes/note.md", "PhD/ink/a.svg"))
    }

    @Test
    fun resolveLinks() {
        assertEquals("attachments/ink/a b.svg", RelativePath.resolve("PhD/note.md", "../attachments/ink/a%20b.svg"))
        assertEquals("PhD/x.svg", RelativePath.resolve("PhD/note.md", "./x.svg?raw#top"))
        assertEquals("attachments/a.svg", RelativePath.resolve("PhD/deep/note.md", "/attachments/a.svg"))
        assertEquals("a+b.svg", RelativePath.resolve("n.md", "a+b.svg"))
        assertNull(RelativePath.resolve("n.md", "https://example.com/a.png"))
        assertNull(RelativePath.resolve("n.md", "data:image/png;base64,xx"))
        assertNull(RelativePath.resolve("n.md", "../../outside.svg"))
    }

    @Test
    fun relativeAndResolveRoundTrip() {
        for ((from, target) in listOf("a/b/n.md" to "a/c/x y.svg", "n.md" to "x.svg", "a/n.md" to "b/c/d.svg")) {
            val link = RelativePath.relative(from, target)
            assertEquals(target, RelativePath.resolve(from, EmbedEncode(link)))
        }
    }

    private fun EmbedEncode(p: String) = cz.inknotes.markdown.EmbedFormatter.encodePath(p)

    // ---------------------------------------------------------------- inserting

    @Test
    fun insertAtLineStartMidLineAndEnd() {
        val embed = "![](x.svg)"
        assertEquals(MdInserter.Edit("![](x.svg)\nabc", 11), MdInserter.insertBlock("abc", 0, embed))
        assertEquals(MdInserter.Edit("ab\n![](x.svg)\nc", 14), MdInserter.insertBlock("abc", 2, embed))
        assertEquals(MdInserter.Edit("abc\n![](x.svg)", 14), MdInserter.insertBlock("abc", 3, embed))
        assertEquals(MdInserter.Edit("a\n![](x.svg)\nb", 13), MdInserter.insertBlock("a\nb", 2, embed))
        assertEquals(MdInserter.Edit("![](x.svg)", 10), MdInserter.insertBlock("", 0, embed))
    }

    @Test
    fun appendUnderHeading() {
        val text = "# Title\n\nintro\n\n## A\n\na text\n\n\n## B\n\nb text\n"
        val a = HeadingParser.parse(text).first { it.title == "A" }
        val edit = MdInserter.appendToSection(text, a, "![](s.svg)")
        assertEquals("# Title\n\nintro\n\n## A\n\na text\n\n![](s.svg)\n\n## B\n\nb text\n", edit.text)
        val end = MdInserter.appendToSection(text, null, "![](s.svg)")
        assertTrue(end.text.endsWith("b text\n\n![](s.svg)\n"))
    }

    @Test
    fun headingsSkipCodeFences() {
        val text = "# One\n```\n# not a heading\n```\n## Two ##\n#nospace\n   ### Three\n"
        assertEquals(listOf("One" to 1, "Two" to 2, "Three" to 3), HeadingParser.parse(text).map { it.title to it.level })
        val one = HeadingParser.parse(text)[0]
        assertEquals(text.length, HeadingParser.sectionEnd(text, one))
    }

    // ---------------------------------------------------------------- line endings

    @Test
    fun crlfAndBomArePreserved() {
        val original = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "# T\r\n\r\nline\r\n".toByteArray()
        val (text, format) = TextCodec.decode(original)
        assertEquals("# T\n\nline\n", text)
        assertEquals("\r\n", format.lineSeparator)
        assertTrue(format.bom)
        assertArrayEquals(original, TextCodec.encode(text, format))
        val edited = TextCodec.encode(text + "more\n", format)
        assertTrue(String(edited, Charsets.UTF_8).endsWith("line\r\nmore\r\n"))
    }

    @Test
    fun lfStaysLf() {
        val (text, format) = TextCodec.decode("a\nb\n".toByteArray())
        assertEquals("\n", format.lineSeparator)
        assertFalse(format.bom)
        assertEquals("a\nb\n", String(TextCodec.encode(text, format)))
    }

    // ---------------------------------------------------------------- undo

    @Test
    fun typingBurstIsOneUndoStep() {
        val h = TextHistory(coalesceMs = 1000)
        var text = ""
        var t = 0L
        for (c in "hello") {
            h.record(TextHistory.Snapshot(text, text.length, text.length), text + c, t)
            text += c; t += 100
        }
        t += 5000
        h.record(TextHistory.Snapshot(text, 5, 5), "$text!", t)
        text += "!"
        val s1 = h.undo(TextHistory.Snapshot(text, 6, 6))!!
        assertEquals("hello", s1.text)
        val s2 = h.undo(s1)!!
        assertEquals("", s2.text)
        assertEquals("hello", h.redo(s2)!!.text)
    }

    @Test
    fun pasteIsItsOwnStep() {
        val h = TextHistory(coalesceMs = 1000)
        h.record(TextHistory.Snapshot("a", 1, 1), "ab", 0)
        h.record(TextHistory.Snapshot("ab", 2, 2), "ab![](x.svg)", 10)
        assertEquals("ab", h.undo(TextHistory.Snapshot("ab![](x.svg)", 12, 12))!!.text)
    }

    // ---------------------------------------------------------------- note files

    @Test
    fun noteSaveKeepsWindowsLineEndingsAndDetectsSyncChanges() {
        val root = tmp.newFolder("vault")
        File(root, "PhD").mkdirs()
        val f = File(root, "PhD/n.md")
        f.writeText("# N\r\n\r\ntext\r\n")
        val fs = FileVaultFs(root)
        val note = NoteFile(fs, "PhD/n.md")
        val text = note.load()
        assertEquals("# N\n\ntext\n", text)
        assertTrue(note.save(text + "more\n") is DocumentStore.SaveResult.Saved)
        assertEquals("# N\r\n\r\ntext\r\nmore\r\n", f.readText())

        f.writeText("changed on Windows\r\n")
        f.setLastModified(f.lastModified() + 5000)
        assertTrue(note.changedExternally())
        val r = note.save("mine\n")
        assertTrue(r is DocumentStore.SaveResult.SavedAsConflict)
        assertEquals("changed on Windows\r\n", f.readText())
    }

    @Test
    fun createNote() {
        val fs = FileVaultFs(tmp.newFolder("v"))
        assertEquals("# Ideas\n\n", NoteFile.create(fs, "PhD/Ideas.md"))
        assertTrue(runCatching { NoteFile.create(fs, "PhD/Ideas.md") }.isFailure)
    }

    // ---------------------------------------------------------------- rendering

    @Test
    fun renderRewritesVaultImagesAndNoteLinks() {
        val md = "# T\n\n![](../attachments/ink/my%20graph.svg)\n\n[next](other.md) [web](https://example.com)\n\n| a | b |\n|---|---|\n| 1 | 2 |\n"
        val html = MarkdownRenderer.renderPage(md, "PhD/n.md") { if (it.endsWith(".svg")) "123" else null }
        assertTrue(html, html.contains("src=\"https://vault.inknotes.invalid/attachments/ink/my%20graph.svg?v=123\""))
        assertTrue(html.contains("data-vault-path=\"attachments/ink/my graph.svg\""))
        assertTrue(html.contains("class=\"sketch\""))
        assertTrue(html.contains("data-vault-path=\"PhD/other.md\""))
        assertTrue(html.contains("href=\"https://example.com\""))
        assertTrue(html.contains("<table>"))
    }

    @Test
    fun vaultUrlRoundTrip() {
        val p = "attachments/ink/a b (conflict 1).svg"
        val url = MarkdownRenderer.vaultUrl(p)
        assertEquals(p, MarkdownRenderer.vaultPathOf(url.removePrefix(MarkdownRenderer.VAULT_ORIGIN.dropLast(1))))
    }
}
