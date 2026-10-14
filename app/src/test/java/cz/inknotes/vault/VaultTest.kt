package cz.inknotes.vault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.LocalDateTime

class VaultTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val time = LocalDateTime.of(2026, 10, 14, 13, 5, 1)

    private fun vault(): Pair<File, FileVaultFs> {
        val root = tmp.newFolder("vault")
        return root to FileVaultFs(root)
    }

    @Test
    fun atomicWriteCreatesFoldersAndLeavesNoTempFile() {
        val (root, fs) = vault()
        fs.writeAtomic("attachments/ink/a.svg", "one".toByteArray())
        fs.writeAtomic("attachments/ink/a.svg", "two".toByteArray())
        assertEquals("two", File(root, "attachments/ink/a.svg").readText())
        assertEquals(listOf("a.svg"), File(root, "attachments/ink").list()!!.toList())
    }

    @Test(expected = VaultAccessException::class)
    fun pathsCannotEscapeVault() {
        val (_, fs) = vault()
        fs.writeAtomic("../outside.txt", byteArrayOf())
    }

    @Test
    fun listReturnsVaultRelativeForwardSlashPaths() {
        val (_, fs) = vault()
        fs.writeAtomic("notes/a.md", "x".toByteArray())
        fs.mkdirs("notes/sub")
        val entries = fs.list("notes").sortedBy { it.path }
        assertEquals(listOf("notes/a.md", "notes/sub"), entries.map { it.path })
        assertEquals(listOf(false, true), entries.map { it.isDirectory })
        assertEquals("a.md", entries[0].name)
    }

    @Test
    fun cleanTempFilesRemovesOnlyLeftovers() {
        val (root, fs) = vault()
        File(root, ".a.svg.inknotes-tmp").writeText("half")
        File(root, ".hidden").writeText("keep")
        File(root, "a.svg").writeText("keep")
        assertEquals(1, fs.cleanTempFiles(""))
        assertEquals(setOf(".hidden", "a.svg"), root.list()!!.toSet())
    }

    @Test
    fun renameRefusesToOverwrite() {
        val (_, fs) = vault()
        fs.writeAtomic("a.svg", "a".toByteArray())
        fs.writeAtomic("b.svg", "b".toByteArray())
        val failed = runCatching { fs.rename("a.svg", "b.svg") }.isFailure
        assertTrue(failed)
        fs.rename("a.svg", "c.svg")
        assertFalse(fs.exists("a.svg"))
        assertTrue(fs.exists("c.svg"))
    }

    @Test
    fun saveOverwritesWhenUnchanged() {
        val (_, fs) = vault()
        val store = DocumentStore(fs) { time }
        val first = store.save("ink/a.svg", null, "v1".toByteArray())
        assertTrue(first is DocumentStore.SaveResult.Saved)
        val second = store.save("ink/a.svg", first.version, "v2".toByteArray())
        assertTrue(second is DocumentStore.SaveResult.Saved)
        assertEquals("v2", String(fs.readBytes("ink/a.svg")))
    }

    @Test
    fun externalChangeDivertsSaveToConflictCopy() {
        val (root, fs) = vault()
        val store = DocumentStore(fs) { time }
        val opened = store.save("ink/a.svg", null, "mine".toByteArray()).version
        // Sync brings a different version (different size and mtime).
        val f = File(root, "ink/a.svg")
        f.writeText("theirs, longer")
        f.setLastModified(opened.stamp.mtime + 5000)

        val result = store.save("ink/a.svg", opened, "mine v2".toByteArray())
        assertTrue(result is DocumentStore.SaveResult.SavedAsConflict)
        assertEquals("ink/a (conflict 20261014-130501).svg", result.path)
        assertEquals("theirs, longer", f.readText())
        assertEquals("mine v2", String(fs.readBytes(result.path)))
    }

    @Test
    fun modifiedTimeResetBySystemIsNotAConflict() {
        val (root, fs) = vault()
        val store = DocumentStore(fs) { time }
        val saved = store.save("n.pdf", null, "v1".toByteArray()).version
        // Android's media database resets the mtime after the rename; the content is the same.
        File(root, "n.pdf").setLastModified(saved.stamp.mtime - 60_000)
        assertFalse(store.changedSince("n.pdf", saved))
        assertTrue(store.save("n.pdf", saved, "v2".toByteArray()) is DocumentStore.SaveResult.Saved)
    }

    @Test
    fun newDocumentWhoseNameAppearedIsNotOverwritten() {
        val (_, fs) = vault()
        fs.writeAtomic("a.svg", "theirs".toByteArray())
        val result = DocumentStore(fs) { time }.save("a.svg", null, "mine".toByteArray())
        assertTrue(result is DocumentStore.SaveResult.SavedAsConflict)
        assertEquals("theirs", String(fs.readBytes("a.svg")))
    }

    @Test
    fun deletedElsewhereIsWrittenBack() {
        val (_, fs) = vault()
        val store = DocumentStore(fs) { time }
        val version = store.save("a.svg", null, "v1".toByteArray()).version
        fs.delete("a.svg")
        assertTrue(store.save("a.svg", version, "v2".toByteArray()) is DocumentStore.SaveResult.Saved)
    }

    @Test
    fun fileNames() {
        assertEquals("ink-20261014-130501.svg", FileNames.sketchName(time))
        assertEquals("a (conflict 20261014-130501).svg", FileNames.conflictPath("a.svg", time))
        assertEquals("d/a (2).svg", FileNames.unique("d/a.svg") { it == "d/a.svg" })
        assertNull(FileNames.windowsProblem("ink 2026 graph.svg"))
        assertTrue(FileNames.windowsProblem("a:b.svg") != null)
        assertTrue(FileNames.windowsProblem("name.") != null)
        assertTrue(FileNames.windowsProblem("CON.svg") != null)
        assertTrue(FileNames.isConflictCopy("notes_conflict-20261014-1305.md"))
        assertTrue(FileNames.isConflictCopy("a (conflicted copy 2026-10-14 130501).md"))
        assertFalse(FileNames.isConflictCopy("conflict theory.md"))
    }
}
