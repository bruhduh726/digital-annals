package cz.inknotes.svg

import kotlinx.serialization.json.Json

/** Reads the editable stroke data back from an InkNotes SVG. */
object SvgReader {

    class UnsupportedVersionException(version: Int) :
        Exception("This sketch was saved by a newer Digital Annals (format $version). Update the app to edit it.")

    private val json = Json { ignoreUnknownKeys = true }
    private val metadataRegex = Regex(
        """<metadata\s+id\s*=\s*"inknotes-data"\s*>(.*?)</metadata>""",
        RegexOption.DOT_MATCHES_ALL,
    )

    /** Returns null for SVGs not made by InkNotes (no metadata), so they can be shown read-only. */
    fun read(svg: String): SketchData? {
        val match = metadataRegex.find(svg) ?: return null
        val payload = unwrapCdata(match.groupValues[1].trim())
        val versionOnly = json.decodeFromString(VersionProbe.serializer(), payload)
        if (versionOnly.formatVersion > SketchData.FORMAT_VERSION) {
            throw UnsupportedVersionException(versionOnly.formatVersion)
        }
        return json.decodeFromString(SketchData.serializer(), payload)
    }

    /** Joins CDATA sections (the writer splits any `]]>` across two sections) or unescapes text. */
    private fun unwrapCdata(text: String): String {
        if (!text.startsWith("<![CDATA[")) {
            return text.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
                .replace("&apos;", "'").replace("&amp;", "&")
        }
        val sb = StringBuilder()
        var rest = text
        while (rest.startsWith("<![CDATA[")) {
            val end = rest.indexOf("]]>")
            require(end >= 0) { "Unterminated CDATA" }
            sb.append(rest, "<![CDATA[".length, end)
            rest = rest.substring(end + 3)
        }
        return sb.toString()
    }

    @kotlinx.serialization.Serializable
    private data class VersionProbe(val formatVersion: Int = 1)
}
