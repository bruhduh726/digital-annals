package cz.inknotes.vault

import cz.inknotes.model.InkBrush
import cz.inknotes.model.InkStroke
import cz.inknotes.sync.SyncState
import cz.inknotes.sync.SyncedFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class VaultMigrationTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var root: File
    private lateinit var fs: FileVaultFs
    private val steps = object : VaultMigration.Steps {
        override var step = VaultMigration.NOT_STARTED
    }

    @Before
    fun setUp() {
        root = tmp.newFolder("vault")
        fs = FileVaultFs(root)
    }

    private fun write(path: String, text: String = path) = File(root, path).apply { parentFile.mkdirs(); writeText(text) }

    private fun read(path: String) = File(root, path).takeIf { it.isFile }?.readText()

    /** All files below the root, vault-relative. */
    private fun tree(): List<String> = root.walkTopDown().filter { it.isFile }
        .map { it.relativeTo(root).path.replace(File.separatorChar, '/') }.sorted().toList()

    @Test
    fun movesVisibleEntriesUnderThePrefixAndKeepsHiddenOnes() {
        write("note.md"); write("attachments/ink/ink-1.svg"); write("projects/a.pdf")
        write(".perf/test.pdf"); write(".x.md.inknotes-tmp")
        VaultMigration(fs, "Documents/Notes", steps).moveFiles()
        assertEquals(
            listOf(
                ".perf/test.pdf", ".x.md.inknotes-tmp",
                "Documents/Notes/attachments/ink/ink-1.svg", "Documents/Notes/note.md", "Documents/Notes/projects/a.pdf",
            ),
            tree(),
        )
        assertEquals("note.md", read("Documents/Notes/note.md"))
        assertEquals(VaultMigration.PLACED, steps.step)
        assertFalse(File(root, VaultMigration.STAGING).exists())
    }

    @Test
    fun handlesAFolderNamedLikeThePrefix() {
        // The vault mirrored server folder "Notes" and has its own subfolder "Notes".
        write("Notes/inner.md"); write("top.md")
        VaultMigration(fs, "Notes", steps).moveFiles()
        assertEquals(listOf("Notes/Notes/inner.md", "Notes/top.md"), tree())
    }

    @Test
    fun crashWhileStagingIsFinishedByTheNextRun() {
        write("a.md"); write("b/c.md"); write("d.pdf")
        var renames = 0
        val crashing = object : VaultFs by fs {
            override fun rename(from: String, to: String) {
                if (++renames == 2) throw IOException("power cut")
                fs.rename(from, to)
            }
        }
        try {
            VaultMigration(crashing, "N", steps).moveFiles()
            fail("expected a crash")
        } catch (_: IOException) {
        }
        assertEquals(VaultMigration.NOT_STARTED, steps.step)
        VaultMigration(fs, "N", steps).moveFiles()
        assertEquals(listOf("N/a.md", "N/b/c.md", "N/d.pdf"), tree())
    }

    @Test
    fun crashBeforePlacingIsFinishedWithoutRestaging() {
        write("a.md")
        var placeAttempts = 0
        val crashing = object : VaultFs by fs {
            override fun rename(from: String, to: String) {
                if (from == VaultMigration.STAGING && ++placeAttempts == 1) throw IOException("power cut")
                fs.rename(from, to)
            }
        }
        try {
            VaultMigration(crashing, "Work/Notes", steps).moveFiles()
            fail("expected a crash")
        } catch (_: IOException) {
        }
        // The parent "Work" was already created at the top; it must not be staged as user data.
        assertEquals(VaultMigration.STAGED, steps.step)
        VaultMigration(fs, "Work/Notes", steps).moveFiles()
        assertEquals(listOf("Work/Notes/a.md"), tree())
    }

    @Test
    fun runningAgainAfterSuccessChangesNothing() {
        write("a.md")
        VaultMigration(fs, "N", steps).moveFiles()
        VaultMigration(fs, "N", steps).moveFiles()
        assertEquals(listOf("N/a.md"), tree())
    }

    @Test
    fun emptyVaultGetsAnEmptyFolder() {
        VaultMigration(fs, "N", steps).moveFiles()
        assertTrue(File(root, "N").isDirectory)
    }

    @Test
    fun remapRules() {
        assertEquals("N/a/b.md", VaultMigration.remap("a/b.md", "N"))
        assertEquals("N", VaultMigration.remap("", "N"))
        assertEquals(".perf/x.pdf", VaultMigration.remap(".perf/x.pdf", "N"))
        assertEquals("a.md", VaultMigration.remap("a.md", ""))
    }

    @Test
    fun syncStateFollowsTheFiles() {
        val old = SyncState(sortedMapOf("a.md" to SyncedFile(1, 2, "e1", "h"), "x/y.pdf" to SyncedFile(3, 4, "e2")), sortedMapOf("x" to "d"))
        val moved = old.remapped { VaultMigration.remap(it, "Notes") }
        assertEquals(setOf("Notes/a.md", "Notes/x/y.pdf"), moved.files.keys)
        assertEquals("e2", moved.files["Notes/x/y.pdf"]!!.etag)
        assertTrue(moved.dirs.isEmpty())
    }

    @Test
    fun recoveryCopiesMove() {
        val r = Recovery(tmp.newFolder("rec"))
        val stroke = InkStroke(InkBrush(InkBrush.PRESSURE_PEN, "#ff000000", 2f, 0.1f), x = listOf(1f), y = listOf(2f), t = listOf(0L), p = listOf(0.5f))
        r.write(Recovery.Copy("a.pdf", 5L, listOf(Recovery.PageStroke(0, stroke))))
        r.write(Recovery.Copy(Recovery.NEW_SKETCH, 6L, emptyList()))
        assertEquals(setOf("a.pdf", Recovery.NEW_SKETCH), r.paths().toSet())
        r.move("a.pdf", "N/a.pdf")
        assertNull(r.find("a.pdf"))
        assertEquals(5L, r.find("N/a.pdf")!!.savedAt)
        r.move("missing.pdf", "N/missing.pdf") // nothing to move
        assertEquals(setOf("N/a.pdf", Recovery.NEW_SKETCH), r.paths().toSet())
    }
}
