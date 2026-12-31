package com.mobileagent.browser

import android.graphics.Color
import android.net.Uri
import android.net.http.SslError
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.HttpAuthHandler
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.mobileagent.util.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Generic, user-visible HTTPS authorization surface for plugins.
 *
 * 通用能力，不含任何具体插件名/桥名：桥别名由插件通过 [EXTRA_BRIDGES]（JSON 数组串）声明，
 * 宿主只在运行时透传/注入。
 */
class PluginAuthBrowserActivity : ComponentActivity() {

    /** 父 WebView + 所有 OAuth 弹窗子 WebView，onDestroy 时统一回收。 */
    private val webViews = mutableListOf<WebView>()

    /** 被异步校验放行的导航地址：loadUrl 前置入，onPageStarted 清掉，避免无限重入。 */
    private val allowedNavigations = mutableSetOf<String>()

    private var webView: WebView? = null
    private var container: FrameLayout? = null
    private var bridgeAliases: List<String> = emptyList()
    private var expectedHost: String? = null

    /** 当前承载 OAuth 弹窗的子 WebView。只允许一层，避免弹窗套弹窗把视图树越堆越深。 */
    private var childWebView: WebView? = null

    /**
     * 每个 WebView 最近一次开始加载的地址，作为桥回传的来源判定依据。
     *
     * 为什么不在桥回调里直接读 [WebView.getUrl]：JS 桥跑在 WebView 的私有线程而不是 UI 线程，
     * 在非 UI 线程读 getUrl 不保证有值（可能返回 null），一旦返回 null 就会把合法回传误判成
     * 来源不合法丢弃，表现为「授权成功但插件永远 pending」。这里改由 onPageStarted（UI 线程）
     * 写入、桥回调只读缓存，既避开线程问题，也保证判定的确实是「发起这次回传的那个 WebView」。
     */
    private val pageUrls: MutableMap<WebView, String> =
        java.util.Collections.synchronizedMap(java.util.WeakHashMap<WebView, String>())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 早期失败（地址校验不过）会在 setContentView 之前 finish，窗口会先闪一帧默认底色；
        // 显式给窗口白色底，避免用户看到一帧黑屏。
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.WHITE))
        val raw = intent.getStringExtra(EXTRA_URL).orEmpty()
        expectedHost = hostOf(raw)
        bridgeAliases = parseBridgeAliases(intent.getStringExtra(EXTRA_BRIDGES).orEmpty())

        // 纯字符串校验（不做 DNS），DNS 解析统一挪到 IO 线程，避免主线程阻塞。
        val pre = BrowserSecurity.check(raw)
        if (!pre.allowed || !pre.url.startsWith("https://", true)) {
            finishWithError("仅允许安全的 HTTPS 授权地址：${pre.reason}")
            return
        }
        AppLog.info(TAG, "onCreate host=$expectedHost bridges=${bridgeAliases.size}")

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(12, 8, 12, 8)
        }
        val title = TextView(this).apply {
            text = "插件授权网页"
            textSize = 18f
            setTextColor(Color.BLACK)
        }
        bar.addView(title, LinearLayout.LayoutParams(0, 48, 1f))
        bar.addView(Button(this).apply { text = "关闭"; setOnClickListener { finish() } })
        root.addView(bar)

        val content = FrameLayout(this)
        container = content
        val placeholder = TextView(this).apply {
            text = "正在校验授权地址…"
            textSize = 15f
            setTextColor(Color.DKGRAY)
            setPadding(24, 24, 24, 24)
        }
        content.addView(placeholder, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))
        root.addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)

        // 返回键优先关掉 OAuth 弹窗（用户直觉：退一层），没有弹窗时才退出整个授权页。
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (dismissChildWebView()) return
                // 父 WebView 有历史时先退历史，避免用户点一次返回就直接丢掉整个授权流程。
                val parent = webView
                if (parent != null && parent.canGoBack()) {
                    parent.goBack()
                    return
                }
                finish()
            }
        })

        lifecycleScope.launch {
            // 代理是可选项：配置失败/降级为直连时继续加载，靠 BrowserSecurity 逐导航校验兜底。
            try {
                val proxyEndpoint = BrowserProxyController.ensureConfigured()
                if (proxyEndpoint != null) {
                    AppLog.info(TAG, "代理已启用")
                } else {
                    AppLog.info(TAG, "代理降级为直连，依赖 BrowserSecurity 逐导航校验")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.error(TAG, "代理配置异常，降级为直连", e)
            }

            val verdict = withContext(Dispatchers.IO) { BrowserSecurity.checkResolved(raw) }
            AppLog.info(TAG, "checkResolved allowed=${verdict.allowed} host=$expectedHost reason=${verdict.reason}")
            if (!verdict.allowed) {
                finishWithError("授权地址不可用：${verdict.reason}")
                return@launch
            }

            val view = buildWebView()
            webView = view
            content.removeAllViews()
            content.addView(
                view,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            view.loadUrl(verdict.url)
        }
    }

    // ---------------------------------------------------------------- WebView 构建

    /** 父/子 WebView 共用：同样的 9 项安全设置 + 同一个导航校验客户端 + 同一组 JS 桥。 */
    private fun buildWebView(): WebView {
        val view = WebView(this)
        with(view.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(true)
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            allowFileAccess = false
            allowContentAccess = false
            @Suppress("DEPRECATION")
            databaseEnabled = false
            safeBrowsingEnabled = true
        }
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest): Boolean {
                val url = request.url.toString()
                // 已在本机异步校验通过、由我们自己 loadUrl 的地址：直接放行，不再二次拦截。
                if (allowedNavigations.remove(url)) {
                    AppLog.info(TAG, "放行已校验导航 host=${hostOf(url)}")
                    return false
                }
                if (!request.url.scheme.equals("https", true)) {
                    AppLog.error(TAG, "拦截非 HTTPS 导航 scheme=${request.url.scheme} host=${hostOf(url)}")
                    toast("已拦截非 HTTPS 地址")
                    return true
                }
                val quick = BrowserSecurity.check(url)
                if (!quick.allowed) {
                    AppLog.error(TAG, "拦截导航（静态校验未通过）host=${hostOf(url)} reason=${quick.reason}")
                    toast("已拦截不安全地址：${quick.reason}")
                    return true
                }
                // DNS 预检必须在 IO 线程：先拦下，校验通过后再放行加载。
                AppLog.info(TAG, "拦截导航待异步校验 host=${hostOf(url)}")
                lifecycleScope.launch {
                    val verdict = withContext(Dispatchers.IO) { BrowserSecurity.checkResolved(url) }
                    runOnUiThread {
                        if (isFinishing || isDestroyed || !webViews.contains(v)) return@runOnUiThread
                        if (verdict.allowed) {
                            AppLog.info(TAG, "导航放行 host=${hostOf(url)}")
                            allowedNavigations.add(verdict.url)
                            v.loadUrl(verdict.url)
                        } else {
                            AppLog.error(TAG, "导航拒绝 host=${hostOf(url)} reason=${verdict.reason}")
                            toast("已拒绝不安全地址：${verdict.reason}")
                        }
                    }
                }
                return true
            }

            /**
             * 子资源（script/image/fetch/iframe 等）不会走 shouldOverrideUrlLoading，必须在这里
             * 逐请求校验，否则页面脚本可借子资源探测本机/内网。复用 [BrowserSecurity.checkResolved]
             * 与父页面同一套判定；拒绝时返回 403 WebResourceResponse。
             *
             * 例外（最小放行）：[BrowserSecurity.checkResolved] 只接受 http/https，会拒绝
             * `about:blank` 过渡页与 data:image 内联图标。这两类不涉及网络，放行不会引入
             * SSRF，故单独放行；但 `file://` / `content://` / `javascript:` / `data:text/html`
             * 等可执行或本地资源一律不放行，由 checkResolved 拒绝。
             */
            private val subresourceHostCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, UrlVerdict>>()

            override fun shouldInterceptRequest(
                v: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                val target = request.url?.toString().orEmpty()
                if (isHarmlessResource(target)) return null
                val uri = request.url
                val scheme = uri?.scheme?.lowercase().orEmpty()
                val hostKey = if ((scheme == "http" || scheme == "https") && !uri?.host.isNullOrBlank()) {
                    "$scheme://${uri!!.host!!.lowercase()}:${uri.port}"
                } else null
                val now = System.currentTimeMillis()
                val cached = hostKey?.let { subresourceHostCache[it] }?.takeIf { now - it.first < 20_000L }?.second
                val check = cached ?: BrowserSecurity.checkResolved(target).also { res ->
                    if (hostKey != null) {
                        if (subresourceHostCache.size > 256) subresourceHostCache.clear()
                        subresourceHostCache[hostKey] = now to res
                    }
                }
                if (!check.allowed) {
                    AppLog.error(TAG, "拦截子资源 host=${hostOf(target)} reason=${check.reason}")
                    return WebResourceResponse(
                        "text/plain",
                        "UTF-8",
                        403,
                        "Blocked by Tolvik browser security",
                        mapOf("Cache-Control" to "no-store"),
                        check.reason.byteInputStream(Charsets.UTF_8)
                    )
                }
                return null
            }

            /** 资源加载失败：仅主帧清理来源缓存子项，避免陈旧 url 影响桥回传判定。 */
            override fun onReceivedError(
                v: WebView,
                request: WebResourceRequest,
                error: WebResourceError
            ) {
                if (request.isForMainFrame) pageUrls.remove(v)
            }

            /** SSL 证书错误：绝不 proceed（would 放行中间人），清理来源缓存并取消加载。 */
            override fun onReceivedSslError(
                v: WebView,
                handler: SslErrorHandler,
                error: SslError
            ) {
                AppLog.error(TAG, "SSL 证书错误，已取消 host=${hostOf(v.url.orEmpty())} primary=${error.primaryError}")
                pageUrls.remove(v)
                handler.cancel()
            }

            override fun onReceivedHttpAuthRequest(
                v: WebView,
                handler: HttpAuthHandler,
                host: String,
                realm: String
            ) {
                val credentials = BrowserProxyController.credentialsFor(host, realm)
                if (credentials != null) handler.proceed(credentials.first, credentials.second) else handler.cancel()
            }

            override fun onPageStarted(v: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                if (url != null) {
                    allowedNavigations.remove(url)
                    // 记录本 WebView 当前地址，桥回传时用它判定来源（不在桥线程读 getUrl）。
                    pageUrls[v] = url
                }
            }

            override fun onPageFinished(v: WebView, url: String?) {
                if (url != null) pageUrls[v] = url
            }

            /**
             * 渲染进程崩溃：返回 true 避免系统杀进程；清理复用现有回收路径。
             * 注意本方法在主线程回调，removeTabOnMain 若要求主线程则直接调，否则用 post。
             */
            override fun onRenderProcessGone(v: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                val crashed = detail?.didCrash() == true
                AppLog.info(TAG, "渲染进程消失：crashed=$crashed host=${hostOf(v?.url.orEmpty())}")
                val target = v ?: return true
                if (target === childWebView) {
                    // 子弹窗：复用 closeChild 的完整回收（含 childWebView 置空）。
                    closeChild(target)
                } else if (webViews.contains(target)) {
                    // 父 WebView：最小清理——停加载、从容器移除、destroy，并从各集合摘除。
                    // 刻意不在此处赋裸 WebViewClient()：那会被 MissingOnRenderProcessGone 判为未处理。
                    runCatching {
                        target.stopLoading()
                        (target.parent as? ViewGroup)?.removeView(target)
                        target.destroy()
                    }.onFailure { AppLog.error(TAG, "回收父 WebView 失败", it) }
                    val wasParent = target === webView
                    if (wasParent) webView = null
                    webViews.remove(target)
                    pageUrls.remove(target)
                    allowedNavigations.clear()
                    if (wasParent && !isFinishing) {
                        finishWithError("浏览器渲染进程已退出，请重试")
                    }
                }
                return true
            }
        }
        view.webChromeClient = createChromeClient()

        webViews.add(view)
        // 仅使用 WebMessageListener：浏览器侧按 allowedOriginRules 与 isMainFrame 校验来源；
        // 旧 WebView 不支持该特性时 fail-closed，不再回退到无主帧源校验的 addJavascriptInterface。
        val useWebMessageListener: Boolean
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            useWebMessageListener = false
            AppLog.error(TAG, "当前 WebView 不支持 WEB_MESSAGE_LISTENER，已拒绝注入登录桥（fail-closed）")
        } else {
            useWebMessageListener = true
            val originRules = bridgeOriginRules()
            bridgeAliases.forEach { alias ->
                runCatching {
                    WebViewCompat.addWebMessageListener(view, alias, originRules) { v, message: WebMessageCompat?, sourceOrigin, isMainFrame, _ ->
                        if (!isMainFrame) {
                            AppLog.error(TAG, "拒绝子 frame 桥回传 alias=$alias originHost=${sourceOrigin.host}")
                            return@addWebMessageListener
                        }
                        if (!hostAllowed(sourceOrigin.host)) {
                            AppLog.error(TAG, "拒绝非白名单源桥回传 alias=$alias originHost=${sourceOrigin.host}")
                            return@addWebMessageListener
                        }
                        val data = message?.data
                        if (!data.isNullOrEmpty()) handleBridgeMessage(alias, data, v)
                    }
                }.onFailure { AppLog.error(TAG, "注入桥失败 alias=$alias wml=$useWebMessageListener", it) }
            }
        }
        AppLog.info(TAG, "已注入桥别名=${bridgeAliases.joinToString(",")} wml=$useWebMessageListener")
        return view
    }

    private fun createChromeClient(): WebChromeClient = object : WebChromeClient() {
        override fun onCreateWindow(
            v: WebView,
            isDialog: Boolean,
            isUserGesture: Boolean,
            resultMsg: android.os.Message
        ): Boolean {
            if (!isUserGesture) {
                AppLog.info(TAG, "拦截非用户手势触发的子窗口请求 isDialog=$isDialog")
                return false
            }
            // 已有弹窗时不再叠加：多层弹窗会把视图树越堆越深，关闭后也难以回到原页面。
            if (childWebView != null) {
                AppLog.info(TAG, "已有 OAuth 弹窗，拒绝再开一层 isDialog=$isDialog")
                return false
            }
            // OAuth 弹窗（如第三方账号选择）在本界面内以覆盖层子 WebView 承接，必须挂载到视图树才有渲染。
            val child = buildWebView()
            childWebView = child
            container?.addView(
                child,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            child.webChromeClient = this
            AppLog.info(TAG, "创建子 WebView（OAuth 弹窗）isDialog=$isDialog")
            (resultMsg.obj as? WebView.WebViewTransport)?.webView = child
            resultMsg.sendToTarget()
            return true
        }

        override fun onCloseWindow(window: WebView) {
            // 页面主动 window.close()（OAuth 完成/取消后常见）：回收该子 WebView 并露出父页面。
            // 父 WebView 不在这里处理——它是本界面的主体，只能由用户点「关闭」或返回键退出。
            if (window === webView) {
                AppLog.info(TAG, "父 WebView 请求关闭窗口，忽略（由用户退出）")
                return
            }
            AppLog.info(TAG, "子 WebView 请求关闭窗口，回收弹窗")
            closeChild(window)
        }
    }

    /**
     * 回收指定的子 WebView（若它是当前弹窗）。幂等：重复调用或传 null 都是安全的。
     * @return 是否真的回收了一个子 WebView
     */
    private fun closeChild(target: WebView?): Boolean {
        if (target == null || target === webView) return false
        val current = childWebView
        if (current !== target) return false
        childWebView = null
        pageUrls.remove(target)
        runCatching {
            target.stopLoading()
            target.webChromeClient = null
            target.webViewClient = object : WebViewClient() {
                /**
                 * 解绑占位客户端，不承担业务清理（清理由本方法调用方 closeChild 完成）。
                 * 返回 true 避免系统杀进程：WebView 即将 destroy，但崩溃仍可能发生在销毁前。
                 */
                override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean = true
            }
            target.removeAllViews()
            (target.parent as? ViewGroup)?.removeView(target)
            target.destroy()
        }.onFailure { AppLog.error(TAG, "回收子 WebView 失败", it) }
        webViews.remove(target)
        return true
    }

    /** 关掉当前 OAuth 弹窗（返回键用）。@return 是否关闭了弹窗 */
    private fun dismissChildWebView(): Boolean {
        val current = childWebView ?: return false
        AppLog.info(TAG, "返回键关闭 OAuth 弹窗")
        return closeChild(current)
    }

    // ---------------------------------------------------------------- JS 桥

    /**
     * 桥消息的统一处理（WebMessageListener 路径）。
     *
     * 来源判定仍基于 [pageUrls] 缓存：WebMessageListener 虽自带 allowedOriginRules 白名单，
     * 但那只是浏览器侧第一道闸；这里再按「发起回传的 WebView 当前承载的主机」判一次，
     * 防止重定向到第三方后残留的桥对象被调用。
     */
    private fun handleBridgeMessage(alias: String, message: String, owner: WebView) {
        if (message.length > MAX_BRIDGE_MESSAGE) {
            AppLog.error(TAG, "回传超长已丢弃 alias=$alias length=${message.length}")
            return
        }
        // 只读缓存（onPageStarted/onPageFinished 在 UI 线程写入），不在桥线程调 WebView.getUrl。
        val sourceUrl = pageUrls[owner]
        val sourceHost = sourceUrl?.let { hostOf(it) }
        if (!hostAllowed(sourceHost)) {
            AppLog.error(
                TAG,
                "回传来源不合法，已丢弃 alias=$alias sourceHost=$sourceHost " +
                    "isChild=${owner !== webView}"
            )
            return
        }
        val obj = runCatching { JSONObject(message) }.getOrNull()
        if (obj == null) {
            AppLog.error(TAG, "回传不是合法 JSON，已丢弃 alias=$alias length=${message.length}")
            return
        }
        val type = obj.optString("type").trim().lowercase()
        val state = obj.optString("state")
        if (type != "success" && type != "failed") {
            AppLog.error(TAG, "回传 type 不受支持，已丢弃 alias=$alias type=$type")
            return
        }
        AuthBridgeResults.put(alias, state, message, verifiedHost = sourceHost.orEmpty())
        // 只记录字段是否存在，绝不打印令牌明文。
        AppLog.info(
            TAG,
            "收到授权回传 type=$type alias=$alias hasState=${state.isNotEmpty()} " +
                "hasAccessToken=${obj.has("accessToken")} hasRefreshToken=${obj.has("refreshToken")}"
        )
        if (type == "success") {
            runOnUiThread { toast("授权完成") }
        }
    }

    /**
     * WebMessageListener 的 allowedOriginRules：精确限定到授权目标主机（https + 任意端口）。
     *
     * 只用 https，不放 http；expectedHost 缺失时返回空集（拒绝所有来源），安全回落。
     * 浏览器侧只有这些 origin 的脚本能调用注入的 JS 对象，比 addJavascriptInterface
     * （任何页面都能调、只能靠宿主回调里再判来源）收紧了一层。
     */
    private fun bridgeOriginRules(): Set<String> {
        val host = expectedHost ?: return emptySet()
        if (host.isBlank()) return emptySet()
        val explicitPort = runCatching { Uri.parse(intent.getStringExtra(EXTRA_URL).orEmpty()).port }.getOrDefault(-1)
        return if (explicitPort in 1..65535 && explicitPort != 443) {
            setOf("https://$host:$explicitPort")
        } else {
            setOf("https://$host")
        }
    }

    private fun hostAllowed(host: String?): Boolean =
        AuthBridgeResults.isBridgeSourceAllowed(expectedHost, host)

    private fun parseBridgeAliases(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<String>()
        for (i in 0 until array.length()) {
            val name = array.optString(i, "").trim()
            // 校验实现收在 AuthBridgeResults，避免与宿主侧桥参数校验各写一份正则、改一处漏一处。
            if (AuthBridgeResults.isValidBridgeName(name) && !out.contains(name)) out.add(name)
        }
        return out
    }

    // ---------------------------------------------------------------- 辅助

    private fun hostOf(url: String): String? =
        runCatching { Uri.parse(url).host }.getOrNull()

    /**
     * 子资源最小放行白名单（见 shouldInterceptRequest）。
     *
     * 只放行两类无网络副作用的资源：
     * - `about:blank`：容器过渡页（buildWebView 创建后 Chrome 可能先请求它）；
     * - 内联位图图标：data URI 且 MIME 为 image/png、image/jpeg、image/webp、image/gif、
     *   image/x-icon 之一。
     *
     * 为什么不放行整个 `data:image/` 前缀：`data:image/svg+xml` 是**可执行 SVG 载体**
     * （可内嵌脚本/外链），不属于「静态图标」，故只枚举不可执行的位图类型白名单。
     * `data:text/html`、`data:application/javascript`、`data:image/svg+xml` 等可执行类型
     * 均不匹配，仍走 checkResolved 被拒；`file://`、`content://`、`javascript:` 同理。
     * 空 URL 也放行——它没有实际请求内容，交给 WebView 自身处理（通常直接失败），
     * 避免把空串送去 DNS 解析产生无意义告警。
     *
     * 匹配用 `data:<mime>;` 或 `data:<mime>,` 边界，避免 `data:image/pngx` 这类前缀伪装。
     */
    private fun isHarmlessResource(url: String): Boolean {
        if (url.isBlank()) return true
        val lower = url.lowercase()
        if (lower == "about:blank") return true
        if (!lower.startsWith("data:")) return false
        // 取 data: 之后、分号或逗号之前的 MIME 部分，精确比对位图白名单。
        val mime = lower.substringAfter("data:", "")
            .substringBefore(';')
            .substringBefore(',')
        return mime in HARMLESS_INLINE_MIMES
    }

    private fun toast(text: String) {
        runCatching { Toast.makeText(this, text, Toast.LENGTH_SHORT).show() }
    }

    private fun finishWithError(message: String) {
        AppLog.error(TAG, "finishWithError reason=$message host=$expectedHost")
        toast(message)
        finish()
    }

    override fun onDestroy() {
        // 父 + 所有子 WebView 全部解绑并销毁，避免弹窗泄漏。
        webViews.forEach { view ->
            runCatching {
                view.stopLoading()
                view.webChromeClient = null
                view.webViewClient = object : WebViewClient() {
                    /**
                     * 解绑占位客户端，不承担业务清理（清理由本方法调用方 onDestroy 完成）。
                     * 返回 true 避免系统杀进程：WebView 即将 destroy，但崩溃仍可能发生在销毁前。
                     */
                    override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean = true
                }
                view.removeAllViews()
                (view.parent as? ViewGroup)?.removeView(view)
                view.destroy()
            }
        }
        AppLog.info(TAG, "onDestroy 已回收 WebView 数量=${webViews.size}")
        webViews.clear()
        pageUrls.clear()
        allowedNavigations.clear()
        container = null
        childWebView = null
        webView = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_URL = "plugin_auth_url"

        /** 插件声明的 JS 桥别名，JSON 数组串，如 ["Foo"]。 */
        const val EXTRA_BRIDGES = "plugin_auth_bridges"

        private const val TAG = "PluginAuth"
        private const val MAX_BRIDGE_MESSAGE = 64 * 1024

        /** 允许内联放行的位图 MIME（不含可执行 SVG；见 isHarmlessResource）。 */
        private val HARMLESS_INLINE_MIMES = setOf(
            "image/png", "image/jpeg", "image/webp", "image/gif", "image/x-icon"
        )
    }
}
