package com.mobileagent.ui.common

import android.annotation.SuppressLint
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.viewinterop.AndroidView
import com.mobileagent.R

/**
 * 消息 WebView 的加固设置。
 *
 * 消息 HTML 来自模型输出，等价于不可信输入：即便关掉 JS，WebView 默认仍允许
 * `file://` 与 `content://` 访问，一段 `<img src="file:///data/data/...">`
 * 就能把应用私有目录里的文件读进页面（并借后续外链发出）。
 * 这里统一关掉文件/内容访问、禁止网络加载与混合内容，只当静态渲染器用。
 *
 * 抽成不可变数据便于单测（WebSettings 本身在 JVM 单测里造不出来）。
 */
internal data class WebViewSecurity(
    val javaScriptEnabled: Boolean = false,
    val allowFileAccess: Boolean = false,
    val allowContentAccess: Boolean = false,
    val allowFileAccessFromFileURLs: Boolean = false,
    val allowUniversalAccessFromFileURLs: Boolean = false,
    val blockNetworkLoads: Boolean = true,
    val loadsImagesAutomatically: Boolean = false,
    val allowMixedContent: Boolean = false
)

/** 应用加固设置。仅做赋值，无逻辑分支，故不单独测（由 [WebViewSecurity] 的默认值兜住）。
 *
 * 显式赋值 deprecated 开关是有意行为：把危险口子关死而不是依赖系统默认值，
 * 系统默认值随 Android 版本变化。故 Suppress 而非改用 Compat（行为等价，多一个依赖不值）。
 */
@SuppressLint("SetJavaScriptEnabled")
@Suppress("DEPRECATION")
internal fun WebSettings.hardenForStaticHtml(security: WebViewSecurity = WebViewSecurity()) {
    javaScriptEnabled = security.javaScriptEnabled
    allowFileAccess = security.allowFileAccess
    allowContentAccess = security.allowContentAccess
    allowFileAccessFromFileURLs = security.allowFileAccessFromFileURLs
    allowUniversalAccessFromFileURLs = security.allowUniversalAccessFromFileURLs
    blockNetworkLoads = security.blockNetworkLoads
    loadsImagesAutomatically = security.loadsImagesAutomatically
    mixedContentMode = if (security.allowMixedContent) {
        WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
    } else {
        WebSettings.MIXED_CONTENT_NEVER_ALLOW
    }
}

/** 用 WebView 渲染一条消息（HTML 直通，纯文本按 pre 转义展示）。 */
@SuppressLint("SetJavaScriptEnabled")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MessageWebScreen(
    content: String,
    onBack: () -> Unit
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.msg_actions_web)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                }
            )
        }
    ) { padding ->
        val fingerprint = androidx.compose.runtime.remember(content) { contentDigest(content) }
        AndroidView(
            modifier = Modifier.fillMaxSize().padding(padding),
            factory = { context ->
                WebView(context).apply {
                    // 只渲染本地内容：不加载外部资源，也不允许访问本机文件/内容提供者，且拦截所有导航跳转（如 intent://）。
                    settings.hardenForStaticHtml()
                    webViewClient = object : android.webkit.WebViewClient() {
                        override fun shouldOverrideUrlLoading(
                            view: WebView?,
                            request: android.webkit.WebResourceRequest?
                        ): Boolean = true

                        @Deprecated("Deprecated in Java")
                        override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean = true

                        override fun onRenderProcessGone(
                            view: WebView?,
                            detail: android.webkit.RenderProcessGoneDetail?
                        ): Boolean {
                            com.mobileagent.util.AppLog.error(
                                "MessageWebView",
                                "WebView 渲染进程异常退出（didCrash=${detail?.didCrash()}），已安全销毁防止宿主崩溃"
                            )
                            view?.let { dead ->
                                (dead.parent as? android.view.ViewGroup)?.removeView(dead)
                                runCatching { dead.destroy() }
                            }
                            return true
                        }
                    }
                    tag = fingerprint
                    loadDataWithBaseURL(null, messageHtml(content), "text/html", "utf-8", null)
                }
            },
            update = { webView ->
                if (webView.tag != fingerprint) {
                    webView.tag = fingerprint
                    webView.loadDataWithBaseURL(null, messageHtml(content), "text/html", "utf-8", null)
                }
            },
            // 离开页面时必须销毁：否则 WebView 会带着渲染进程/原生内存泄漏
            onRelease = { webView -> webView.stopLoading(); webView.destroy() }
        )
    }
}

private fun contentDigest(content: String): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
        .digest(content.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }
}
