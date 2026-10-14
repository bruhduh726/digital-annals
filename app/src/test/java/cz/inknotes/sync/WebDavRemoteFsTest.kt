package cz.inknotes.sync

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class WebDavRemoteFsTest {

    private val server = MockWebServer()
    private lateinit var fs: WebDavRemoteFs

    @Before
    fun setUp() {
        server.start()
        val base = server.url("/remote.php/dav/files/tom/My%20Notes/")
        fs = WebDavRemoteFs(NextcloudApi.authedClient("tom", "app-pass"), base)
    }

    @After
    fun tearDown() = server.shutdown()

    private fun multistatus(vararg responses: String) =
        """<?xml version="1.0"?><d:multistatus xmlns:d="DAV:" xmlns:oc="http://owncloud.org/ns">${responses.joinToString("")}</d:multistatus>"""

    private fun entry(href: String, etag: String, size: Long? = null, dir: Boolean = false) = """
        <d:response><d:href>$href</d:href>
          <d:propstat><d:prop>
            <d:getetag>&quot;$etag&quot;</d:getetag>
            ${if (size != null) "<d:getcontentlength>$size</d:getcontentlength>" else ""}
            <d:resourcetype>${if (dir) "<d:collection/>" else ""}</d:resourcetype>
          </d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
          <d:propstat><d:prop><oc:missing/></d:prop><d:status>HTTP/1.1 404 Not Found</d:status></d:propstat>
        </d:response>"""

    @Test
    fun listParsesNextcloudResponseAndSkipsTheFolderItself() {
        server.enqueue(
            MockResponse().setResponseCode(207).setBody(
                multistatus(
                    entry("/remote.php/dav/files/tom/My%20Notes/attachments/", "d1", dir = true),
                    entry("/remote.php/dav/files/tom/My%20Notes/attachments/ink/", "d2", dir = true),
                    entry("/remote.php/dav/files/tom/My%20Notes/attachments/my%20graph%20%281%29.svg", "abc", 1234),
                ),
            ),
        )
        val list = fs.list("attachments")
        val req = server.takeRequest()
        assertEquals("PROPFIND", req.method)
        assertEquals("1", req.getHeader("Depth"))
        assertEquals("/remote.php/dav/files/tom/My%20Notes/attachments/", req.path)
        assertTrue(req.getHeader("Authorization")!!.startsWith("Basic "))
        assertEquals(
            listOf(
                RemoteEntry("attachments/ink", true, "d2", 0),
                RemoteEntry("attachments/my graph (1).svg", false, "abc", 1234),
            ),
            list,
        )
    }

    @Test(expected = RemoteNotFoundException::class)
    fun listMissingFolder() {
        server.enqueue(MockResponse().setResponseCode(404))
        fs.list("nope")
    }

    @Test
    fun statMissingIsNull() {
        server.enqueue(MockResponse().setResponseCode(404))
        assertNull(fs.stat("a.svg"))
    }

    @Test
    fun uploadSendsPreconditionsAndReturnsEtag() {
        server.enqueue(MockResponse().setResponseCode(204).setHeader("OC-ETag", "\"new1\""))
        val etag = fs.upload("ink/a b.svg", "x".toByteArray(), ifMatch = "old1")
        val req = server.takeRequest()
        assertEquals("PUT", req.method)
        assertEquals("/remote.php/dav/files/tom/My%20Notes/ink/a%20b.svg", req.path)
        assertEquals("\"old1\"", req.getHeader("If-Match"))
        assertEquals("new1", etag)

        server.enqueue(MockResponse().setResponseCode(201).setHeader("ETag", "W/\"new2\""))
        assertEquals("new2", fs.upload("c.svg", byteArrayOf(), mustNotExist = true))
        assertEquals("*", server.takeRequest().getHeader("If-None-Match"))
    }

    @Test(expected = PreconditionFailedException::class)
    fun uploadConflict() {
        server.enqueue(MockResponse().setResponseCode(412))
        fs.upload("a.svg", byteArrayOf(), ifMatch = "old")
    }

    @Test(expected = AuthException::class)
    fun unauthorized() {
        server.enqueue(MockResponse().setResponseCode(401))
        fs.download("a.svg")
    }

    @Test
    fun mkdirsCreatesEachLevelAndToleratesExisting() {
        server.enqueue(MockResponse().setResponseCode(405))
        server.enqueue(MockResponse().setResponseCode(201))
        fs.mkdirs("attachments/ink")
        assertEquals("/remote.php/dav/files/tom/My%20Notes/attachments", server.takeRequest().path)
        val second = server.takeRequest()
        assertEquals("MKCOL", second.method)
        assertEquals("/remote.php/dav/files/tom/My%20Notes/attachments/ink", second.path)
    }

    @Test
    fun serverAndDavUrls() {
        assertEquals("https://cloud.example.com", NextcloudApi.normalizeServer("cloud.example.com/"))
        assertEquals("https://cloud.example.com/nc", NextcloudApi.normalizeServer("https://cloud.example.com/nc/index.php"))
        // '@' is legal in a URL path, so e-mail-style user ids stay unencoded.
        assertEquals(
            "https://c.example.com/remote.php/dav/files/tom@x.cz/PhD/Notes/",
            NextcloudApi.davUrl("https://c.example.com", "tom@x.cz", "/PhD/Notes").toString(),
        )
        assertEquals("https://c.example.com/remote.php/dav/files/tom/", NextcloudApi.davUrl("https://c.example.com", "tom", "").toString())
    }
}
