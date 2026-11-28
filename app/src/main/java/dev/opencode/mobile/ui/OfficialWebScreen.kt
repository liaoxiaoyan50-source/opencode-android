package dev.opencode.mobile.ui

import android.content.Intent
import android.net.Uri
import android.view.ViewGroup
import android.webkit.HttpAuthHandler
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.opencode.mobile.engine.EngineState
import dev.opencode.mobile.engine.OpenCodeV2

/**
 * Hosts the official V2 web client served by the same OpenCode server process.
 * Credentials are supplied only in WebView's HTTP Basic Auth challenge callback;
 * they are never placed in the URL, JavaScript, or a request log.
 */
@Composable
internal fun OfficialWebScreen(
    client: EngineClient?,
    engineState: EngineState,
    onOpenSettings: () -> Unit,
    onOpenTerminal: () -> Unit,
) {
    val context = LocalContext.current
    var activeWebView by remember { mutableStateOf<WebView?>(null) }

    BackHandler(enabled = activeWebView?.canGoBack() == true) {
        activeWebView?.goBack()
    }

    Column(Modifier.fillMaxSize()) {
        SimpleTopBar(
            title = "OpenCode V2",
            onBack = null,
            actions = {
                TextButton(onClick = onOpenTerminal) { Text("终端") }
                TextButton(onClick = onOpenSettings) { Text("设置") }
            },
        )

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
                if (engineState is EngineState.Installing) {
                    CircularProgressIndicator(Modifier.padding(top = 16.dp))
                }
                Button(
                    modifier = Modifier.padding(top = 20.dp),
                    onClick = onOpenSettings,
                ) { Text("打开设置") }
            }
        } else {
            val baseUrl = client.baseUrl.trimEnd('/')
            val origin = Uri.parse(baseUrl)
            val pageUrl = OpenCodeV2.webUrl(baseUrl)
            val password = client.password

            key(baseUrl, password) {
                var loading by remember { mutableStateOf(true) }
                var pageError by remember { mutableStateOf<String?>(null) }

                Box(Modifier.weight(1f).fillMaxWidth()) {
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
                                webChromeClient = WebChromeClient()
                                webViewClient = object : WebViewClient() {
                                    override fun onReceivedHttpAuthRequest(
                                        view: WebView,
                                        handler: HttpAuthHandler,
                                        host: String,
                                        realm: String?,
                                    ) {
                                        if (host.equals(origin.host, ignoreCase = true)) {
                                            // V2 fixes the Basic Auth username to "opencode".
                                            handler.proceed("opencode", password)
                                        } else {
                                            handler.cancel()
                                        }
                                    }

                                    override fun onPageStarted(
                                        view: WebView,
                                        url: String?,
                                        favicon: android.graphics.Bitmap?,
                                    ) {
                                        loading = true
                                        pageError = null
                                    }

                                    override fun onPageFinished(view: WebView, url: String?) {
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
                                loadUrl(pageUrl)
                            }
                        },
                        update = { webView ->
                            activeWebView = webView
                            if (webView.url.isNullOrBlank()) webView.loadUrl(pageUrl)
                        },
                    )

                    if (loading) {
                        CircularProgressIndicator(
                            modifier = Modifier.align(Alignment.TopCenter).padding(12.dp)
                        )
                    }
                    pageError?.let { message ->
                        Column(
                            modifier = Modifier.align(Alignment.Center).padding(20.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text("官方 V2 Web UI 加载失败：$message")
                            Button(
                                modifier = Modifier.padding(top = 12.dp),
                                onClick = {
                                    pageError = null
                                    loading = true
                                    activeWebView?.reload()
                                },
                            ) { Text("重新加载") }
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
