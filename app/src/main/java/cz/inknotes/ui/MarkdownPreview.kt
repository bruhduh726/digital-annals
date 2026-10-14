package cz.inknotes.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import cz.inknotes.markdown.MarkdownRenderer
import cz.inknotes.vault.VaultFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream

/**
 * Rendered note in a WebView. Vault files (sketches, images) are served from the virtual origin
 * [MarkdownRenderer.VAULT_ORIGIN] straight from [fs]; tapping a sketch or note link calls [onOpen].
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun MarkdownPreview(
    fs: VaultFs,
    notePath: String,
    markdown: String,
    initialScrollY: Int,
    onScrollSaved: (Int) -> Unit,
    onOpen: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val openCallback by rememberUpdatedState(onOpen)
    var webView by remember { mutableStateOf<WebView?>(null) }
    var html by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(markdown, notePath) {
        html = withContext(Dispatchers.Default) {
            MarkdownRenderer.renderPage(markdown, notePath) { p -> runCatching { fs.stat(p)?.mtime?.toString() }.getOrNull() }
        }
    }
    LaunchedEffect(webView, html) {
        val w = webView ?: return@LaunchedEffect
        val page = html ?: return@LaunchedEffect
        val dir = notePath.substringBeforeLast('/', "")
        val base = if (dir.isEmpty()) MarkdownRenderer.VAULT_ORIGIN else MarkdownRenderer.vaultUrl(dir) + "/"
        w.loadDataWithBaseURL(base, page, "text/html", "utf-8", null)
    }
    DisposableEffect(Unit) {
        onDispose { webView?.let { onScrollSaved(it.scrollY) } }
    }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            WebView(ctx).apply {
                settings.javaScriptEnabled = true
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                settings.cacheMode = WebSettings.LOAD_NO_CACHE
                var restored = false
                webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                        val url = request.url
                        if (url.host != MarkdownRenderer.VAULT_HOST) return null
                        val path = MarkdownRenderer.vaultPathOf(url.encodedPath ?: "") ?: return notFound()
                        return runCatching {
                            WebResourceResponse(mimeOf(path), null, ByteArrayInputStream(fs.readBytes(path)))
                        }.getOrElse { notFound() }
                    }

                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                        // External links open in the browser; nothing navigates the preview away.
                        val url = request.url
                        if (url.scheme == "http" || url.scheme == "https") {
                            if (url.host != MarkdownRenderer.VAULT_HOST) {
                                runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, url)) }
                            }
                        }
                        return true
                    }

                    override fun onPageFinished(view: WebView, url: String?) {
                        if (!restored && initialScrollY > 0) {
                            restored = true
                            view.postDelayed({ view.scrollTo(0, initialScrollY) }, 50)
                        }
                    }
                }
                addJavascriptInterface(object {
                    private val main = Handler(Looper.getMainLooper())

                    @JavascriptInterface
                    fun open(path: String) {
                        main.post { openCallback(path) }
                    }
                }, "InkNotes")
                webView = this
            }
        },
    )
}

private fun notFound() = WebResourceResponse("text/plain", "utf-8", 404, "Not found", emptyMap(), ByteArrayInputStream(ByteArray(0)))

private fun mimeOf(path: String): String = when (path.substringAfterLast('.').lowercase()) {
    "svg" -> "image/svg+xml"
    "png" -> "image/png"
    "jpg", "jpeg" -> "image/jpeg"
    "gif" -> "image/gif"
    "webp" -> "image/webp"
    "css" -> "text/css"
    else -> "application/octet-stream"
}
