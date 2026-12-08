package cz.inknotes.sync

import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.net.URLDecoder
import javax.xml.parsers.DocumentBuilderFactory

/**
 * [RemoteFs] over WebDAV. [base] is the remote root folder, e.g.
 * `https://cloud.example.com/remote.php/dav/files/USER/Notes/` (must end with `/`).
 * The [client] adds authentication.
 */
class WebDavRemoteFs(private val client: OkHttpClient, private val base: HttpUrl) : RemoteFs {

    init {
        require(base.encodedPath.endsWith("/")) { "base must end with /" }
    }

    private val basePath = decode(base.encodedPath)

    fun url(path: String): HttpUrl {
        val b = base.newBuilder()
        // Drop the empty segment of the trailing slash before appending.
        if (base.pathSegments.lastOrNull() == "") b.removePathSegment(base.pathSegments.size - 1)
        path.split('/').filter { it.isNotEmpty() }.forEach { b.addPathSegment(it) }
        return b.build()
    }

    override fun list(dir: String): List<RemoteEntry> {
        val dirUrl = url(dir).newBuilder().addPathSegment("").build() // trailing slash for collections
        val entries = propfind(dirUrl, depth = "1") ?: throw RemoteNotFoundException(dir)
        val self = dir.trim('/')
        return entries.filter { it.path != self }
    }

    override fun stat(path: String): RemoteEntry? = propfind(url(path), depth = "0")?.firstOrNull()

    override fun download(path: String): Pair<ByteArray, String> {
        client.newCall(Request.Builder().url(url(path)).get().build()).execute().use { r ->
            if (r.code == 404) throw RemoteNotFoundException(path)
            checkOk(r, path)
            val bytes = r.body!!.bytes()
            val etag = etagOf(r) ?: stat(path)?.etag ?: throw RemoteException("No ETag for $path")
            return bytes to etag
        }
    }

    override fun upload(path: String, bytes: ByteArray, ifMatch: String?, mustNotExist: Boolean): String {
        val req = Request.Builder().url(url(path)).put(bytes.toRequestBody(OCTET))
        ifMatch?.let { req.header("If-Match", "\"$it\"") }
        if (mustNotExist) req.header("If-None-Match", "*")
        client.newCall(req.build()).execute().use { r ->
            if (r.code == 412) throw PreconditionFailedException(path)
            checkOk(r, path)
            return etagOf(r) ?: stat(path)?.etag ?: throw RemoteException("No ETag after uploading $path")
        }
    }

    override fun delete(path: String, ifMatch: String?) {
        val req = Request.Builder().url(url(path)).delete()
        ifMatch?.let { req.header("If-Match", "\"$it\"") }
        client.newCall(req.build()).execute().use { r ->
            if (r.code == 404) return
            if (r.code == 412) throw PreconditionFailedException(path)
            checkOk(r, path)
        }
    }

    override fun mkdirs(dir: String) {
        val parts = dir.split('/').filter { it.isNotEmpty() }
        for (i in parts.indices) {
            val sub = parts.subList(0, i + 1).joinToString("/")
            client.newCall(Request.Builder().url(url(sub)).method("MKCOL", null).build()).execute().use { r ->
                // 405: already exists.
                if (r.code != 201 && r.code != 405) checkOk(r, sub)
            }
        }
    }

    /** Null on 404. */
    private fun propfind(target: HttpUrl, depth: String): List<RemoteEntry>? {
        val req = Request.Builder().url(target)
            .method("PROPFIND", PROPFIND_BODY.toRequestBody(XML))
            .header("Depth", depth)
            .build()
        client.newCall(req).execute().use { r ->
            if (r.code == 404) return null
            checkOk(r, target.encodedPath)
            return parseMultistatus(r.body!!.bytes())
        }
    }

    fun parseMultistatus(xml: ByteArray): List<RemoteEntry> {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = factory.newDocumentBuilder().parse(ByteArrayInputStream(xml))
        val responses = doc.getElementsByTagNameNS(DAV, "response")
        val result = ArrayList<RemoteEntry>(responses.length)
        for (i in 0 until responses.length) {
            val resp = responses.item(i) as Element
            val href = decode(text(resp, "href") ?: continue)
            if (!href.startsWith(basePath.trimEnd('/'))) continue
            // Only use properties from the 200 OK propstat.
            val props = (0 until resp.getElementsByTagNameNS(DAV, "propstat").length)
                .map { resp.getElementsByTagNameNS(DAV, "propstat").item(it) as Element }
                .firstOrNull { (text(it, "status") ?: "").contains(" 200 ") } ?: continue
            val isDir = props.getElementsByTagNameNS(DAV, "collection").length > 0
            val rel = href.removePrefix(basePath.trimEnd('/')).trim('/')
            result += RemoteEntry(
                path = rel,
                isDirectory = isDir,
                etag = normalizeEtag(text(props, "getetag") ?: ""),
                size = text(props, "getcontentlength")?.toLongOrNull() ?: 0L,
                modified = text(props, "getlastmodified")?.let(::parseHttpDate) ?: 0L,
            )
        }
        return result
    }

    private fun text(parent: Element, localName: String): String? {
        val nodes = parent.getElementsByTagNameNS(DAV, localName)
        return if (nodes.length == 0) null else nodes.item(0).textContent?.trim()
    }

    private fun etagOf(r: Response): String? = (r.header("OC-ETag") ?: r.header("ETag"))?.let(::normalizeEtag)

    private fun checkOk(r: Response, what: String) {
        if (r.code == 401) throw AuthException()
        if (!r.isSuccessful) throw RemoteException("Server error ${r.code} for $what")
    }

    companion object {
        private const val DAV = "DAV:"
        private val XML = "application/xml; charset=utf-8".toMediaType()
        private val OCTET = "application/octet-stream".toMediaType()
        private const val PROPFIND_BODY = """<?xml version="1.0" encoding="utf-8"?>
<d:propfind xmlns:d="DAV:"><d:prop><d:getetag/><d:getcontentlength/><d:getlastmodified/><d:resourcetype/></d:prop></d:propfind>"""

        fun normalizeEtag(etag: String) = etag.removePrefix("W/").trim('"')

        private fun parseHttpDate(s: String): Long? = runCatching {
            java.time.ZonedDateTime.parse(s, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
        }.getOrNull()

        private fun decode(s: String): String = URLDecoder.decode(s.replace("+", "%2B"), "UTF-8")
    }
}
