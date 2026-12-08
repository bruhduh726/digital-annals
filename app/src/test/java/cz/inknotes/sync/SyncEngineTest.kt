package cz.inknotes.sync

import cz.inknotes.vault.FileVaultFs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.LocalDateTime

/** In-memory server with ETags that change on every write. */
class FakeRemote : RemoteFs {
    val files = sortedMapOf<String, Pair<ByteArray, String>>()
    val dirs = sortedSetOf<String>()
    private var counter = 0
    private fun nextEtag() = "e${++counter}"

    fun put(path: String, text: String) {
        files[path] = text.toByteArray() to nextEtag()
    }

    fun text(path: String) = files[path]?.first?.let { String(it) }

    private fun allDirs(): Set<String> = dirs + files.keys.flatMap { p ->
        val parts = p.split('/')
        (1 until parts.size).map { parts.subList(0, it).joinToString("/") }
    }

    /** Like Nextcloud: changes whenever anything below the folder changes. */
    fun dirEtag(dir: String) = "d" + files.filterKeys { it.startsWith("$dir/") }.map { (p, v) -> p + v.second }.hashCode()

    val listed = ArrayList<String>()

    override fun list(dir: String): List<RemoteEntry> {
        listed += dir.trim('/')
        val d = dir.trim('/')
        if (d.isNotEmpty() && d !in allDirs()) throw RemoteNotFoundException(d)
        val prefix = if (d.isEmpty()) "" else "$d/"
        val childFiles = files.filterKeys { it.startsWith(prefix) && !it.removePrefix(prefix).contains('/') }
            .map { (p, v) -> RemoteEntry(p, false, v.second, v.first.size.toLong()) }
        val childDirs = allDirs().filter { it.startsWith(prefix) && it != d && !it.removePrefix(prefix).contains('/') }
            .map { RemoteEntry(it, true, dirEtag(it), 0) }
        return childFiles + childDirs
    }

    override fun stat(path: String) = files[path]?.let { RemoteEntry(path, false, it.second, it.first.size.toLong()) }

    override fun download(path: String) = files[path] ?: throw RemoteNotFoundException(path)

    override fun upload(path: String, bytes: ByteArray, ifMatch: String?, mustNotExist: Boolean): String {
        val existing = files[path]
        if (mustNotExist && existing != null) throw PreconditionFailedException(path)
        if (ifMatch != null && existing?.second != ifMatch) throw PreconditionFailedException(path)
        val etag = nextEtag()
        files[path] = bytes to etag
        return etag
    }

    override fun delete(path: String, ifMatch: String?) {
        val existing = files[path] ?: return
        if (ifMatch != null && existing.second != ifMatch) throw PreconditionFailedException(path)
        files.remove(path)
    }

    override fun mkdirs(dir: String) {
        dirs += dir
    }
}

class SyncEngineTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var root: File
    private lateinit var local: FileVaultFs
    private val remote = FakeRemote()
    private val store = MemorySyncStateStore()
    private val time = LocalDateTime.of(2026, 10, 14, 15, 0, 0)
    private val all = listOf(SyncScope.Mirror(""))

    @Before
    fun setUp() {
        root = tmp.newFolder("vault")
        local = FileVaultFs(root)
    }

    private fun engine() = SyncEngine(local, remote, store) { time }

    private fun writeLocal(path: String, text: String) {
        val f = File(root, path)
        f.parentFile.mkdirs()
        val before = if (f.exists()) f.lastModified() else 0L
        f.writeText(text)
        // Make sure the mtime changes even on coarse-grained file systems.
        f.setLastModified(maxOf(before + 2000, f.lastModified()))
    }

    private fun readLocal(path: String) = File(root, path).takeIf { it.exists() }?.readText()

    @Test
    fun firstSyncUploadsLocalAndDownloadsRemote() {
        writeLocal("attachments/ink/a.svg", "A")
        remote.put("notes/n.md", "N")
        val r = engine().sync(all)
        assertEquals(listOf("attachments/ink/a.svg"), r.uploaded)
        assertEquals(listOf("notes/n.md"), r.downloaded)
        assertEquals("A", remote.text("attachments/ink/a.svg"))
        assertEquals("N", readLocal("notes/n.md"))
        assertTrue(remote.dirs.contains("attachments/ink"))
        assertEquals(0, engine().sync(all).changes)
    }

    @Test
    fun localEditUploadsAndRemoteEditDownloads() {
        writeLocal("a.svg", "v1"); remote.put("b.md", "v1")
        engine().sync(all)
        writeLocal("a.svg", "v2-local")
        remote.put("b.md", "v2-remote")
        val r = engine().sync(all)
        assertEquals(listOf("a.svg"), r.uploaded)
        assertEquals(listOf("b.md"), r.downloaded)
        assertEquals("v2-local", remote.text("a.svg"))
        assertEquals("v2-remote", readLocal("b.md"))
    }

    @Test
    fun deletionsPropagateBothWays() {
        writeLocal("a.svg", "A"); writeLocal("b.svg", "B")
        engine().sync(all)
        File(root, "a.svg").delete()
        remote.files.remove("b.svg")
        val r = engine().sync(all)
        assertEquals(listOf("a.svg"), r.deletedRemote)
        assertEquals(listOf("b.svg"), r.deletedLocal)
        assertFalse(remote.files.containsKey("a.svg"))
        assertFalse(File(root, "b.svg").exists())
    }

    @Test
    fun bothEditedKeepsBothVersions() {
        writeLocal("a.svg", "v1")
        engine().sync(all)
        writeLocal("a.svg", "mine")
        remote.put("a.svg", "theirs")
        val r = engine().sync(all)
        val copy = "a (conflict 20261014-150000).svg"
        assertEquals(listOf(copy), r.conflicts)
        assertEquals("theirs", readLocal("a.svg"))
        assertEquals("mine", readLocal(copy))
        assertEquals("mine", remote.text(copy))
        assertEquals("theirs", remote.text("a.svg"))
        assertEquals(0, engine().sync(all).changes)
    }

    @Test
    fun editBeatsDelete() {
        writeLocal("a.svg", "v1"); writeLocal("b.svg", "v1")
        engine().sync(all)
        File(root, "a.svg").delete(); remote.put("a.svg", "edited on server")
        remote.files.remove("b.svg"); writeLocal("b.svg", "edited here")
        val r = engine().sync(all)
        assertEquals(listOf("a.svg"), r.downloaded)
        assertEquals(listOf("b.svg"), r.uploaded)
        assertEquals("edited on server", readLocal("a.svg"))
        assertEquals("edited here", remote.text("b.svg"))
    }

    @Test
    fun resetModifiedTimeIsNotALocalEdit() {
        writeLocal("a.pdf", "v1")
        engine().sync(all)
        // Same content, different mtime (as Android does after renames), and an edit on the server.
        File(root, "a.pdf").setLastModified(File(root, "a.pdf").lastModified() - 60_000)
        remote.put("a.pdf", "edited on the PC")
        val r = engine().sync(all)
        assertEquals(listOf("a.pdf"), r.downloaded)
        assertEquals(0, r.conflicts.size)
        assertEquals("edited on the PC", readLocal("a.pdf"))
    }

    @Test
    fun identicalFilesOnBothSidesAreJustRecorded() {
        writeLocal("a.md", "same"); remote.put("a.md", "same")
        val r = engine().sync(all)
        assertEquals(0, r.changes)
        assertTrue("a.md" in store.load().files)
    }

    @Test
    fun differentNewFilesWithSameNameConflict() {
        writeLocal("a.md", "mine"); remote.put("a.md", "theirs")
        val r = engine().sync(all)
        assertEquals(1, r.conflicts.size)
        assertEquals("theirs", readLocal("a.md"))
    }

    @Test
    fun massDeletionNeedsConfirmation() {
        for (i in 1..10) writeLocal("ink/s$i.svg", "$i")
        engine().sync(all)
        for (i in 1..8) File(root, "ink/s$i.svg").delete()
        try {
            engine().sync(all)
            fail("expected MassDeletionException")
        } catch (e: SyncEngine.MassDeletionException) {
            assertEquals(8, e.paths.size)
        }
        assertEquals(10, remote.files.size) // nothing touched
        val r = engine().sync(all, allowMassDeletion = true)
        assertEquals(8, r.deletedRemote.size)
    }

    @Test
    fun hiddenAndTempFilesAreIgnored() {
        writeLocal(".a.svg.inknotes-tmp", "x")
        writeLocal(".obsidian/config", "x")
        remote.put(".nextcloud/state", "x")
        remote.put("big.part", "x")
        assertEquals(0, engine().sync(all).changes)
    }

    @Test
    fun folderScopeOnlyTouchesThatFolder() {
        writeLocal("ink/a.svg", "A"); writeLocal("notes/n.md", "N")
        val r = engine().sync(listOf(SyncScope.Folder("ink")))
        assertEquals(listOf("ink/a.svg"), r.uploaded)
        assertFalse(remote.files.containsKey("notes/n.md"))
    }

    @Test
    fun singleFileScope() {
        writeLocal("ink/a.svg", "A"); writeLocal("ink/b.svg", "B")
        val r = engine().sync(listOf(SyncScope.File("ink/a.svg")))
        assertEquals(listOf("ink/a.svg"), r.uploaded)
        assertEquals(1, remote.files.size)
    }

    @Test
    fun serverChangeDuringSyncIsNotOverwritten() {
        writeLocal("a.svg", "v1")
        engine().sync(all)
        writeLocal("a.svg", "v2")
        // Remote that changes the file between listing and upload.
        val sneaky = object : RemoteFs by remote {
            override fun upload(path: String, bytes: ByteArray, ifMatch: String?, mustNotExist: Boolean): String {
                remote.put(path, "server edit")
                return remote.upload(path, bytes, ifMatch, mustNotExist)
            }
        }
        val r = SyncEngine(local, sneaky, store) { time }.sync(all)
        assertEquals(1, r.errors.size)
        assertEquals("server edit", remote.text("a.svg"))
        // Next sync sees both changed and keeps both.
        val r2 = engine().sync(all)
        assertEquals(1, r2.conflicts.size)
    }

    @Test
    fun interruptedSyncResumesWithoutFalseConflicts() {
        writeLocal("a.svg", "A"); writeLocal("b.svg", "B")
        val failing = object : RemoteFs by remote {
            override fun upload(path: String, bytes: ByteArray, ifMatch: String?, mustNotExist: Boolean): String =
                if (path == "b.svg") throw RemoteException("network down") else remote.upload(path, bytes, ifMatch, mustNotExist)
        }
        val r = SyncEngine(local, failing, store) { time }.sync(all)
        assertEquals(listOf("a.svg"), r.uploaded)
        assertEquals(1, r.errors.size)
        val r2 = engine().sync(all)
        assertEquals(listOf("b.svg"), r2.uploaded)
        assertEquals(0, r2.conflicts.size)
    }

    // --- On demand: the vault mirrors the whole Nextcloud, but only local/known files sync. ---

    private val onDemand = listOf(SyncScope.Folder(""))

    private fun open(path: String) = engine().sync(listOf(SyncScope.File(path)))

    @Test
    fun onDemandNeverDownloadsFilesOnlyOnTheServer() {
        remote.put("Projects/A/report.docx", "doc")
        remote.put("Projects/A/x.md", "X")
        remote.put("Photos/2026/img.jpg", "jpg")
        writeLocal("Notes/n.md", "N")
        val r = engine().sync(onDemand)
        assertEquals(listOf("Notes/n.md"), r.uploaded)
        assertTrue(r.downloaded.isEmpty())
        assertFalse(File(root, "Projects").exists())
        assertEquals("N", remote.text("Notes/n.md"))
        // Only the folders of local files were listed, not the whole tree.
        assertFalse(remote.listed.any { it.startsWith("Projects") || it.startsWith("Photos") })
    }

    @Test
    fun openingDownloadsAndThenTheFileSyncsBothWays() {
        remote.put("Projects/A/x.md", "v1")
        remote.put("Projects/A/other.md", "O")
        assertEquals(listOf("Projects/A/x.md"), open("Projects/A/x.md").downloaded)
        assertEquals("v1", readLocal("Projects/A/x.md"))

        remote.put("Projects/A/x.md", "v2 from PC")
        assertEquals(listOf("Projects/A/x.md"), engine().sync(onDemand).downloaded)
        assertEquals("v2 from PC", readLocal("Projects/A/x.md"))

        writeLocal("Projects/A/x.md", "v3 tablet")
        assertEquals(listOf("Projects/A/x.md"), engine().sync(onDemand).uploaded)
        assertEquals("v3 tablet", remote.text("Projects/A/x.md"))
        assertFalse(File(root, "Projects/A/other.md").exists())
    }

    @Test
    fun remoteDeletionOfATrackedFileDeletesItHere() {
        remote.put("P/a.md", "A"); remote.put("P/b.md", "B")
        open("P/a.md"); open("P/b.md")
        remote.files.remove("P/a.md")
        val r = engine().sync(onDemand)
        assertEquals(listOf("P/a.md"), r.deletedLocal)
        assertFalse(File(root, "P/a.md").exists())
        // A whole folder deleted on the server.
        remote.files.remove("P/b.md")
        assertEquals(listOf("P/b.md"), engine().sync(onDemand).deletedLocal)
    }

    @Test
    fun newLocalFileUploadsIntoAnyFolder() {
        remote.put("Projects/A/existing.pdf", "E")
        writeLocal("Projects/A/new.md", "new")
        writeLocal("Projects/B/notebook.pdf", "nb")
        val r = engine().sync(onDemand)
        assertEquals(listOf("Projects/A/new.md", "Projects/B/notebook.pdf"), r.uploaded)
        assertTrue(remote.dirs.contains("Projects/B"))
        assertFalse(File(root, "Projects/A/existing.pdf").exists())
    }

    @Test
    fun unchangedFoldersAreNotListedAgain() {
        remote.put("Deep/er/still/x.md", "X")
        remote.put("Other/big/tree.bin", "T")
        open("Deep/er/still/x.md")
        engine().sync(onDemand) // records the folder ETags
        remote.listed.clear()
        assertEquals(0, engine().sync(onDemand).changes)
        assertEquals(listOf(""), remote.listed) // only the root

        remote.put("Deep/er/still/x.md", "X2")
        remote.listed.clear()
        assertEquals(listOf("Deep/er/still/x.md"), engine().sync(onDemand).downloaded)
        assertEquals(listOf("", "Deep", "Deep/er", "Deep/er/still"), remote.listed)

        // Thorough (manual) syncs list the folders even when their ETags are unchanged.
        remote.listed.clear()
        engine().sync(onDemand, thorough = true)
        assertEquals(listOf("", "Deep", "Deep/er", "Deep/er/still"), remote.listed)
    }

    @Test
    fun newLocalNameThatAlreadyExistsOnTheServerKeepsBoth() {
        remote.put("A/x.md", "X"); remote.put("A/y.md", "server y")
        open("A/x.md")
        engine().sync(onDemand) // folder A now looks unchanged
        writeLocal("A/y.md", "tablet y")
        val r = engine().sync(onDemand)
        assertEquals(1, r.conflicts.size)
        assertEquals("server y", remote.text("A/y.md"))
        assertEquals("tablet y", remote.text(r.conflicts[0]))
        assertEquals("server y", readLocal("A/y.md"))
    }

    @Test
    fun failedDownloadIsRetriedEvenThoughItsFolderWasListed() {
        remote.put("A/x.md", "v1")
        open("A/x.md")
        engine().sync(onDemand)
        remote.put("A/x.md", "v2")
        val failing = object : RemoteFs by remote {
            override fun download(path: String) = throw RemoteException("network down")
        }
        assertEquals(1, SyncEngine(local, failing, store) { time }.sync(onDemand).errors.size)
        assertEquals(listOf("A/x.md"), engine().sync(onDemand).downloaded)
        assertEquals("v2", readLocal("A/x.md"))
    }

    @Test
    fun offlineFolderIsMirroredAndTheRestIsOnDemand() {
        remote.put("Notes/a.md", "A")
        remote.put("Notes/sub/b.pdf", "B")
        remote.put("Elsewhere/c.md", "C")
        val r = engine().sync(listOf(SyncScope.Folder(""), SyncScope.Mirror("Notes")))
        assertEquals(listOf("Notes/a.md", "Notes/sub/b.pdf"), r.downloaded)
        assertFalse(File(root, "Elsewhere").exists())
    }

    @Test
    fun onDemandMassDeletionStillNeedsConfirmation() {
        for (i in 1..10) remote.put("P/s$i.md", "$i")
        for (i in 1..10) open("P/s$i.md")
        for (i in 1..8) remote.files.remove("P/s$i.md")
        try {
            engine().sync(onDemand)
            fail("expected MassDeletionException")
        } catch (e: SyncEngine.MassDeletionException) {
            assertEquals(8, e.paths.size)
        }
        assertTrue(File(root, "P/s1.md").exists())
    }
}
