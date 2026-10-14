package cz.inknotes.markdown

import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.ext.task.list.items.TaskListItemsExtension
import org.commonmark.node.Image
import org.commonmark.node.Link
import org.commonmark.node.Node
import org.commonmark.parser.Parser
import org.commonmark.renderer.html.AttributeProvider
import org.commonmark.renderer.html.HtmlRenderer

/**
 * Markdown to an HTML page for the preview WebView. Relative image and note links are rewritten to
 * the virtual vault origin [VAULT_ORIGIN] (served from the vault by the WebView, never the network)
 * and tagged with `data-vault-path` so taps can open sketches and notes.
 */
object MarkdownRenderer {

    /** Reserved `.invalid` TLD: can never resolve to a real host. */
    const val VAULT_HOST = "vault.inknotes.invalid"
    const val VAULT_ORIGIN = "https://$VAULT_HOST/"

    private val extensions = listOf(TablesExtension.create(), StrikethroughExtension.create(), TaskListItemsExtension.create())
    private val parser = Parser.builder().extensions(extensions).build()

    /**
     * @param version cache-busting token per vault path (e.g. file mtime), so an edited sketch
     *   shows its new version.
     */
    fun renderPage(markdown: String, notePath: String, version: (String) -> String? = { null }): String {
        val renderer = HtmlRenderer.builder()
            .extensions(extensions)
            .attributeProviderFactory { VaultLinks(notePath, version) }
            .build()
        val body = renderer.render(parser.parse(markdown))
        return PAGE.replace("%BODY%", body)
    }

    /** URL under the vault origin for a vault path, each segment percent-encoded. */
    fun vaultUrl(vaultPath: String): String =
        VAULT_ORIGIN + vaultPath.split('/').joinToString("/") { seg ->
            java.net.URLEncoder.encode(seg, "UTF-8").replace("+", "%20")
        }

    /** Inverse of [vaultUrl]: the vault path for a request URL path, or null. */
    fun vaultPathOf(urlPath: String): String? =
        urlPath.trimStart('/').takeIf { it.isNotEmpty() }?.split('/')?.joinToString("/") {
            java.net.URLDecoder.decode(it.replace("+", "%2B"), "UTF-8")
        }

    private class VaultLinks(private val notePath: String, private val version: (String) -> String?) : AttributeProvider {
        override fun setAttributes(node: Node, tagName: String, attributes: MutableMap<String, String>) {
            when (node) {
                is Image -> {
                    val target = RelativePath.resolve(notePath, node.destination) ?: return
                    val v = version(target)
                    attributes["src"] = vaultUrl(target) + (v?.let { "?v=$it" } ?: "")
                    attributes["data-vault-path"] = target
                    if (target.endsWith(".svg", ignoreCase = true)) attributes["class"] = "sketch"
                }
                is Link -> {
                    val target = RelativePath.resolve(notePath, node.destination) ?: return
                    if (target.endsWith(".md", ignoreCase = true)) attributes["data-vault-path"] = target
                }
            }
        }
    }

    private val PAGE = """<!doctype html>
<html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<style>
  body { font: 17px/1.6 -apple-system, "Segoe UI", Roboto, sans-serif; color: #1f2328; background: #fff;
         max-width: 900px; margin: 0 auto; padding: 20px 28px 120px; }
  h1, h2 { border-bottom: 1px solid #d8dee4; padding-bottom: .3em; }
  h1, h2, h3, h4 { line-height: 1.25; margin: 1.4em 0 .6em; }
  img { max-width: 100%; }
  img.sketch { display: block; margin: 8px 0; border-radius: 4px; cursor: pointer; }
  img.sketch:active { outline: 3px solid #1e88e5; }
  code { background: #f2f4f6; padding: .15em .35em; border-radius: 4px; font-size: 90%; }
  pre { background: #f2f4f6; padding: 12px 14px; border-radius: 6px; overflow-x: auto; }
  pre code { background: none; padding: 0; }
  blockquote { margin: 0; padding: 0 1em; color: #59636e; border-left: 4px solid #d1d9e0; }
  table { border-collapse: collapse; }
  th, td { border: 1px solid #d1d9e0; padding: 6px 12px; }
  a { color: #0969da; }
  li input[type=checkbox] { margin-right: .4em; }
</style></head>
<body>%BODY%
<script>
  document.addEventListener('click', function (e) {
    var el = e.target.closest('[data-vault-path]');
    if (el && window.InkNotes) { e.preventDefault(); InkNotes.open(el.getAttribute('data-vault-path')); }
  });
</script>
</body></html>"""
}
