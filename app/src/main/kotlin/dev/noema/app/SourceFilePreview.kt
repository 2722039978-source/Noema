package dev.noema.app

import androidx.core.text.htmlEncode

import androidx.compose.ui.res.stringResource

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.noema.design.NoemaAction
import dev.noema.design.NoemaActionVariant
import dev.noema.design.NoemaColors
import dev.noema.design.NoemaSpacing
import dev.noema.design.NoemaTypography

internal const val SourceFilePreviewMaxBytes = 512 * 1024

internal fun isHtmlPreview(name: String, mime: String? = null): Boolean =
    mime == "text/html" || name.substringAfterLast('.', "").lowercase() in setOf("html", "htm")

@Composable
internal fun SourceFilePreview(name: String, text: String, html: Boolean) {
    val labelContext = androidx.compose.ui.platform.LocalContext.current
    var renderHtml by remember(name, text) { mutableStateOf(false) }
    var copied by remember(name, text) { mutableStateOf(false) }
    val context = LocalContext.current
    Column(verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
        Row(Modifier.padding(horizontal = NoemaSpacing.Medium),
            horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small), verticalAlignment = Alignment.CenterVertically) {
            if (html) {
                NoemaAction(stringResource(R.string.ui_source_code), { renderHtml = false },
                    if (!renderHtml) NoemaActionVariant.Primary else NoemaActionVariant.Outlined)
                NoemaAction(stringResource(R.string.ui_local_preview), { renderHtml = true },
                    if (renderHtml) NoemaActionVariant.Primary else NoemaActionVariant.Outlined)
            }
            if (!renderHtml) NoemaAction(if (copied) labelContext.getString(R.string.detail_copied) else labelContext.getString(R.string.detail_copy), {
                context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText(name, text))
                copied = true
            })
        }
        if (renderHtml) {
            key(text) {
                AndroidView(
                    factory = { createPreviewWebView(it, text) },
                    modifier = Modifier.fillMaxWidth().height(420.dp),
                    onReset = null,
                    onRelease = { view ->
                        view.stopLoading()
                        view.destroy()
                    },
                )
            }
        } else NumberedSource(text)
    }
}

@Composable
private fun NumberedSource(text: String) {
    val lines = remember(text) { text.lines() }
    var currentPage by remember(text) { mutableIntStateOf(0) }
    val pageSize = 120
    val pageCount = (lines.size + pageSize - 1) / pageSize
    val start = currentPage * pageSize
    val end = minOf(start + pageSize, lines.size)
    if (pageCount > 1) {
        Row(Modifier.padding(horizontal = NoemaSpacing.Medium),
            horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small), verticalAlignment = Alignment.CenterVertically) {
            NoemaAction(stringResource(R.string.ui_previous_page), { currentPage-- }, enabled = currentPage > 0)
            Text("${currentPage + 1} / $pageCount", style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
            NoemaAction(stringResource(R.string.ui_next_page), { currentPage++ }, enabled = currentPage + 1 < pageCount)
        }
    }
    SelectionContainer {
        Column(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(NoemaSpacing.Medium)) {
            for (i in start until end) {
                Row(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Medium)) {
                    androidx.compose.foundation.text.selection.DisableSelection {
                        Text((i + 1).toString(), Modifier.widthIn(min = 34.dp), style = NoemaTypography.Code, color = NoemaColors.InkMuted)
                    }
                    Text(lines[i].ifEmpty { " " }, Modifier.widthIn(max = 2_048.dp), style = NoemaTypography.Code, color = NoemaColors.Ink)
                }
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled") // The preview has no origin, native bridge, storage, navigation or resource loader.
@Suppress("DEPRECATION")
internal fun createPreviewWebView(context: Context, html: String): WebView = WebView(context).apply {
    settings.apply {
        allowFileAccess = false
        allowContentAccess = false
        allowFileAccessFromFileURLs = false
        allowUniversalAccessFromFileURLs = false
        blockNetworkLoads = true
        blockNetworkImage = true
        domStorageEnabled = false
        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        cacheMode = WebSettings.LOAD_NO_CACHE
        setGeolocationEnabled(false)
        setSupportMultipleWindows(false)
        javaScriptCanOpenWindowsAutomatically = false
        javaScriptEnabled = true
    }
    setNetworkAvailable(false)
    setDownloadListener { _, _, _, _, _ -> }
    webViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = !isPreviewDocument(request)

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
            if (isPreviewDocument(request)) null
            else WebResourceResponse("text/plain", "UTF-8", 403, "Blocked", emptyMap(), byteArrayOf().inputStream())

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            if (url != "about:blank") view.stopLoading()
        }

        private fun isPreviewDocument(request: WebResourceRequest): Boolean =
            !request.isForMainFrame && request.url.toString() == "about:srcdoc"
    }
    loadDataWithBaseURL(null, isolatedHtmlDocument(html, context.getString(R.string.html_frame_title)), "text/html", "UTF-8", null)
}

private fun isolatedHtmlDocument(html: String, title: String): String {
    val source = html.removePrefix("\uFEFF")
    val doctype = HtmlDoctype.find(source)
    val body = source.substring(doctype?.range?.last?.plus(1) ?: 0)
    val sandboxedDocument = (doctype?.value ?: "<!DOCTYPE html>") + PreviewRestrictions + body
    val srcdoc = sandboxedDocument.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;")
    return """
        <!DOCTYPE html>
        <meta charset="utf-8">
        <meta name="viewport" content="width=device-width, initial-scale=1">
        <meta http-equiv="Content-Security-Policy" content="$PreviewPolicy; frame-src about:">
        <body style="margin:0">
        <iframe title="${title.htmlEncode()}" sandbox="allow-scripts"
          style="display:block;width:100%;height:100vh;border:0" srcdoc="$srcdoc"></iframe>
    """.trimIndent()
}

private val HtmlDoctype = Regex("^\\s*<!doctype\\s+html[^>]*>", RegexOption.IGNORE_CASE)
private const val PreviewPolicy = "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; " +
    "img-src data:; connect-src 'none'; worker-src 'none'; form-action 'none'; base-uri 'none'; webrtc 'block'"

private val PreviewRestrictions = """
    <meta charset="utf-8">
    <meta http-equiv="x-dns-prefetch-control" content="off">
    <meta http-equiv="Content-Security-Policy" content="$PreviewPolicy; frame-src 'none'">
    <script>
    (() => {
      for (const member of ['RTCPeerConnection', 'webkitRTCPeerConnection']) {
        Object.defineProperty(window, member, {value: undefined, writable: false, configurable: false});
      }
    })();
    </script>
""".trimIndent()
