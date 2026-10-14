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

    override fun list(dir: String): List<RemoteEntry> {
        val d = dir.trim('/')
        if (d.isNotEmpty() && d !in allDirs()) throw RemoteNotFoundException(d)
        val prefix = if (d.isEmpty()) "" else "$d/"
        val childFiles = files.filterKeys { it.startsWith(prefix) && !it.removePrefix(prefix).contains('/') }
            .map { (p, v) -> RemoteEntry(p, false, v.second, v.first.size.toLong()) }
        val childDirs = allDirs().filter { it.startsWith(prefix) && it != d && !it.removePrefix(prefix).contains('/') }
            .map { RemoteEntry(it, true, "d", 0) }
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
    private val all = listOf(SyncScope.Folder(""))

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
}
