package dev.opencode.mobile.ui

import android.content.Intent
import android.net.Uri
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.opencode.mobile.engine.EngineState
import dev.opencode.mobile.engine.OpenCodeV2

/**
 * Hosts the upstream V2 web client served by the same OpenCode server process.
 *
 * V2 browser auth must use the official pairing flow:
 * 1. POST /api/pair with HTTP Basic Auth via EngineClient.
 * 2. Open /auth/connect/{code} in WebView.
 * 3. The server exchanges the one-time code for its browser session cookie and
 *    redirects to the official web application.
 *
 * The Basic Auth password is never placed in a URL or passed into WebView.
 */
@Composable
internal fun OfficialWebScreen(
    client: EngineClient?,
    engineState: EngineState,
    pageScale: Float,
    onOpenSettings: () -> Unit,
    webFileChooserChromeClient: WebFileChooserChromeClient,
) {
    DisposableEffect(webFileChooserChromeClient) {
        onDispose { webFileChooserChromeClient.cancelPending() }
    }

    var activeWebView by remember { mutableStateOf<WebView?>(null) }

    BackHandler(enabled = activeWebView?.canGoBack() == true) {
        activeWebView?.goBack()
    }

    Box(Modifier.fillMaxSize()) {
        if (client == null) {
            Column(
                modifier = Modifier.fillMaxSize().padding(24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = when (engineState) {
                        is EngineState.Installing -> "正在安装 OpenCode V2 运行环境…"
                        is EngineState.Starting -> "正在启动 OpenCode V2 服务…"
                        is EngineState.Failed -> "OpenCode V2 启动失败：${engineState.reason}"
                        EngineState.Stopped -> "OpenCode 服务尚未启动"
                        is EngineState.Ready -> "正在连接 OpenCode V2…"
                    },
                    style = MaterialTheme.typography.bodyLarge,
                )
                if (engineState is EngineState.Installing || engineState is EngineState.Starting) {
                    CircularProgressIndicator(Modifier.padding(top = 16.dp))
                }
                Button(
                    modifier = Modifier.padding(top = 20.dp),
                    onClick = onOpenSettings,
                ) { Text("打开设置") }
            }
        } else {
            val activeClient = client
            val baseUrl = activeClient.baseUrl.trimEnd('/')
            val origin = Uri.parse(baseUrl)
            val passwordIdentity = activeClient.password

            key(baseUrl, passwordIdentity) {
                var pairingUrl by remember { mutableStateOf<String?>(null) }
                var loading by remember { mutableStateOf(true) }
                var pageError by remember { mutableStateOf<String?>(null) }
                var pairingAttempt by remember { mutableStateOf(0) }

                LaunchedEffect(baseUrl, passwordIdentity, pairingAttempt) {
                    pairingUrl = null
                    loading = true
                    pageError = null
                    when (val result = activeClient.createPairingCode()) {
                        is ApiResult.Ok -> {
                            val code = result.value.optText("code")
                            if (code.isNullOrBlank()) {
                                loading = false
                                pageError = "V2 配对接口响应缺少 code"
                            } else {
                                pairingUrl = runCatching {
                                    OpenCodeV2.pairUrl(baseUrl, code)
                                }.getOrElse {
                                    loading = false
                                    pageError = "V2 配对码格式无效"
                                    null
                                }
                            }
                        }
                        is ApiResult.Err -> {
                            loading = false
                            pageError = "生成 Web 配对码失败：HTTP ${result.code} ${result.message.take(100)}"
                        }
                        is ApiResult.Network -> {
                            loading = false
                            pageError = "无法连接 OpenCode 服务：${result.message.take(100)}"
                        }
                    }
                }

                Box(Modifier.fillMaxSize()) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { viewContext ->
                            WebView(viewContext).apply {
                                layoutParams = ViewGroup.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                )
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.allowFileAccess = false
                                settings.allowContentAccess = false
                                settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                settings.javaScriptCanOpenWindowsAutomatically = false
                                // The official page is hosted in a same-origin iframe and scaled
                                // with the inverse-size + CSS transform technique used by Acode.
                                settings.useWideViewPort = true
                                settings.loadWithOverviewMode = false
                                settings.setSupportZoom(false)
                                settings.builtInZoomControls = false
                                settings.displayZoomControls = false
                                settings.textZoom = 100
                                CookieManager.getInstance().setAcceptCookie(true)
                                CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
                                webChromeClient = webFileChooserChromeClient
                                webViewClient = object : WebViewClient() {
                                    override fun onPageStarted(
                                        view: WebView,
                                        url: String?,
                                        favicon: android.graphics.Bitmap?,
                                    ) {
                                        loading = true
                                        pageError = null
                                    }

                                    override fun onPageFinished(view: WebView, url: String?) {
                                        CookieManager.getInstance().flush()
                                        loading = false
                                    }

                                    override fun onReceivedError(
                                        view: WebView,
                                        request: WebResourceRequest,
                                        error: WebResourceError,
                                    ) {
                                        if (request.isForMainFrame) {
                                            loading = false
                                            pageError = error.description?.toString() ?: "网页加载失败"
                                        }
                                    }

                                    override fun onReceivedSslError(
                                        view: WebView,
                                        handler: SslErrorHandler,
                                        error: android.net.http.SslError,
                                    ) {
                                        handler.cancel()
                                        loading = false
                                        pageError = "HTTPS 证书校验失败"
                                    }

                                    override fun shouldOverrideUrlLoading(
                                        view: WebView,
                                        request: WebResourceRequest,
                                    ): Boolean {
                                        val target = request.url
                                        if (isSameOrigin(target, origin)) return false
                                        if (target.scheme == "https" || target.scheme == "http") {
                                            runCatching {
                                                viewContext.startActivity(
                                                    Intent(Intent.ACTION_VIEW, target)
                                                )
                                            }
                                        }
                                        return true
                                    }
                                }
                                activeWebView = this
                            }
                        },
                        update = { webView ->
                            activeWebView = webView
                            val target = pairingUrl
                            if (target != null && webView.tag != target) {
                                webView.tag = target
                                webView.loadDataWithBaseURL(
                                    baseUrl,
                                    OfficialWebViewport.html(target, pageScale),
                                    "text/html",
                                    "UTF-8",
                                    null,
                                )
                            } else if (target != null) {
                                // Zoom changes must not replay the one-time V2 pairing URL.
                                webView.evaluateJavascript(
                                    OfficialWebViewport.scaleScript(pageScale),
                                    null,
                                )
                            }
                        },
                        onRelease = { webView ->
                            // AndroidView does not destroy WebView automatically. Without this,
                            // every client/credential change leaks a Chromium instance and keeps
                            // the previous session cookie alive in the process-global store.
                            if (activeWebView === webView) activeWebView = null
                            runCatching { webView.stopLoading() }
                            runCatching { webView.loadUrl("about:blank") }
                            runCatching { webView.destroy() }
                        },
                    )

                    if (loading && pageError == null) {
                        CircularProgressIndicator(
                            modifier = Modifier.align(Alignment.TopCenter).padding(12.dp)
                        )
                    }
                    pageError?.let { message ->
                        Column(
                            modifier = Modifier.align(Alignment.Center).padding(20.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text("官方 V2 Web UI 连接失败：$message")
                            Button(
                                modifier = Modifier.padding(top = 12.dp),
                                onClick = { pairingAttempt++ },
                            ) { Text("重新配对并加载") }
                        }
                    }
                }
            }
        }
    }
}

private fun isSameOrigin(candidate: Uri, expected: Uri): Boolean {
    if (!candidate.scheme.equals(expected.scheme, ignoreCase = true)) return false
    if (!candidate.host.equals(expected.host, ignoreCase = true)) return false
    fun port(uri: Uri): Int = if (uri.port != -1) uri.port
        else if (uri.scheme.equals("https", ignoreCase = true)) 443 else 80
    return port(candidate) == port(expected)
}
