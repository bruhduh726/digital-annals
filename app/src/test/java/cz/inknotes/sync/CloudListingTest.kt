package cz.inknotes.sync

import cz.inknotes.markdown.NoteEmbeds
import cz.inknotes.vault.FileStamp
import cz.inknotes.vault.VaultEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CloudListingTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun local(path: String, dir: Boolean = false) = VaultEntry(path, dir, FileStamp(1000, 1))
    private fun remote(path: String, dir: Boolean = false) = RemoteEntry(path, dir, "e", 1, 2000)

    @Test
    fun mergesLocalAndServerEntries() {
        val items = BrowserListing.merge(
            local = listOf(local("P/here.md"), local("P/both.pdf"), local("P/sub", dir = true), local("P/.hidden")),
            remote = listOf(remote("P/both.pdf"), remote("P/cloud.md"), remote("P/photo.jpg"), remote("P/sub", dir = true), remote("P/cloudsub", dir = true)),
            tracked = emptySet(),
        )
        assertEquals(listOf("P/cloudsub", "P/sub", "P/both.pdf", "P/cloud.md", "P/here.md", "P/photo.jpg"), items.map { it.path })
        val byName = items.associateBy { it.name }
        assertFalse(byName["both.pdf"]!!.cloudOnly)
        assertTrue(byName["cloud.md"]!!.cloudOnly)
        assertTrue(byName["cloud.md"]!!.editable)
        assertFalse(byName["photo.jpg"]!!.editable)
        assertTrue(byName["cloudsub"]!!.editable)
        assertEquals(1000L, byName["both.pdf"]!!.modified)
        assertEquals(2000L, byName["cloud.md"]!!.modified)
    }

    @Test
    fun fileDeletedHereButNotYetSyncedIsHidden() {
        val items = BrowserListing.merge(emptyList(), listOf(remote("gone.md"), remote("new.md")), tracked = setOf("gone.md"))
        assertEquals(listOf("new.md"), items.map { it.path })
    }

    @Test
    fun offlineWithoutListingShowsLocalOnly() {
        assertEquals(listOf("a.md"), BrowserListing.merge(listOf(local("a.md")), null, emptySet()).map { it.path })
    }

    @Test
    fun editableKinds() {
        assertTrue(FileKinds.isEditable("a.MD", onDevice = false))
        assertTrue(FileKinds.isEditable("a.pdf", onDevice = false))
        assertTrue(FileKinds.isEditable("ink-20261014-150000.svg", onDevice = false))
        assertFalse(FileKinds.isEditable("logo.svg", onDevice = false))
        assertTrue(FileKinds.isEditable("logo.svg", onDevice = true))
        assertFalse(FileKinds.isEditable("thesis.docx", onDevice = true))
        assertFalse(FileKinds.isEditable("data.zip", onDevice = false))
    }

    @Test
    fun listingCacheRoundTrip() {
        val cache = ListingCache(tmp.newFolder("listings"))
        assertNull(cache.load("P"))
        cache.save("P", listOf(remote("P/a.md"), remote("P/sub", dir = true)))
        cache.save("", listOf(remote("P", dir = true)))
        assertEquals(listOf(remote("P/a.md"), remote("P/sub", dir = true)), cache.load("P"))
        assertEquals(listOf(remote("P", dir = true)), cache.load(""))
    }

    @Test
    fun noteEmbedsResolveRelativeToTheNote() {
        val md = """
            # Title
            ![](../attachments/ink/ink-1.svg)
            ![photo](<img/my photo.jpg> "t") and [a link](other.md)
            ![](https://example.com/x.png) ![](/root.png) ![](data.csv)
        """.trimIndent()
        assertEquals(
            listOf("P/attachments/ink/ink-1.svg", "P/notes/img/my photo.jpg", "root.png"),
            NoteEmbeds.imagePaths("P/notes/n.md", md),
        )
    }
}
