package com.mobileagent.browser

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.mobileagent.util.AppLog
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONTokener
import kotlin.coroutines.resume
import java.lang.ref.WeakReference

/**
 * 内置浏览器引擎：**单实例 + 单 WebView**（1.21.24）。
 *
 * 设计取舍：不做多标签、不做 WebView 池。工具层一次只读一页，多开只会多出
 * 「模型以为在看 A 页，WebView 实际停在 B 页」这类错位。
 *
 * 生命周期：
 * - WebView 第一次用到时创建，之后常驻（连续读同一站点不必重建渲染进程）
 * - 创建即挂到宿主 Activity 的 DecorView（[bindActivity]），尺寸等于屏幕、平移到可视区外
 * - [destroy] 才是真销毁
 *
 * 线程：所有 WebView 调用都封送到主线程；对外 suspend 方法调用方不必关心线程。
 */
internal object BrowserEngine {

    private const val DEFAULT_PAGE_TIMEOUT_MS = 15_000L
    private const val JS_TIMEOUT_MS = 8_000L

    /** wait_for 的轮询间隔与总预算（外部工具超时 55s，留余量）。 */
    private const val WAIT_POLL_MS = 250L
    private const val WAIT_MAX_MS = 30_000L

    /** 截图落盘目录（相对 context.cacheDir）。 */
    private const val SHOT_DIR = "shots"

    /** 闲置回收（1.21.29，P5）：无页面操作 5 分钟就销毁 WebView 与标签，别让它常驻吃内存。 */
    private const val IDLE_TIMEOUT_MS = 300_000L

    /** 闲置检查的重查间隔：有在途操作时顺延这么久再看一次。 */
    private const val IDLE_RECHECK_MS = 20_000L

    private val lock = Mutex()
    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }

    // ---- 闲置回收（1.21.29，P5）----

    /** 在途操作计数：>0 时不回收（eval 挂起时销毁 WebView 会拿到空结果）。 */
    private val inFlight = java.util.concurrent.atomic.AtomicInteger(0)

    /** 闲置阈值；单测可调小。 */
    internal var idleTimeoutMs: Long = IDLE_TIMEOUT_MS

    /** 最后一次页面操作时刻（uptimeMillis）；0 = 还没动过，不参与回收判定。 */
    @Volatile
    private var lastTouchedAt = 0L

    private val idleRunnable = Runnable { runIdleCheck() }

    // ---- 多标签池（1.21.28，P4）----
    //
    // 每个标签有自己的 WebView 与页面状态；下面这几个 var 是「当前标签」的视图，
    // 保持旧调用点（act/evalJs/waitFor/screenshot…）一行不改。

    private val tabsLock = Any()
    private val tabs = LinkedHashMap<Int, BrowserTab>()
    @Volatile private var activeTabId = 0
    private var nextTabId = 1

    /** 没有活动标签时 [current] 仍要可读（例如 URL 被安全策略拦下、还没建页面）。 */
    private var orphanPage: BrowserPage = BrowserPage()

    private val activeTab: BrowserTab? get() = synchronized(tabsLock) { tabs[activeTabId] }
    private val webView: WebView? get() = activeTab?.view
    private var page: BrowserPage
        get() = activeTab?.page ?: orphanPage
        set(value) {
            activeTab?.page = value
            orphanPage = value
        }
    private var pendingLoad: CompletableDeferred<BrowserPage>?
        get() = activeTab?.pendingLoad
        set(value) {
            activeTab?.pendingLoad = value
        }
    private var lastError: String
        get() = activeTab?.lastError ?: ""
        set(value) {
            activeTab?.lastError = value
        }

    private fun tabOf(view: WebView): BrowserTab? = synchronized(tabsLock) { tabs.values.firstOrNull { it.view === view } }

    // ---- 页面观测（1.21.27，browser_read 的 view=console / view=network 用）----

    /** 控制台一行。只留最近 [OBSERVE_CAP] 条，避免长驻页面把内存吃光。 */
    internal data class ConsoleLine(
        val level: String,
        val message: String,
        val source: String,
        val line: Int
    )

    /** 一条网络请求。只拿得到请求侧，拿不到响应码与响应体（WebView 不暴露）。 */
    internal data class NetLine(
        val method: String,
        val url: String,
        val mainFrame: Boolean
    )

    /** 一次截图的落盘结果。 */
    internal data class Shot(
        val path: String,
        val name: String,
        val width: Int,
        val height: Int,
        val bytes: Long
    )

    private const val OBSERVE_CAP = 200
    private val SENSITIVE_QUERY_KEY_REGEX = Regex("(?i)(token|code|key|sig|signature|auth|secret|password|passwd|session|cookie)")
    private val consoleLines = ArrayDeque<ConsoleLine>()
    private val consoleLock = Any()
    private val netLines = ArrayDeque<NetLine>()
    private val netLock = Any()

    /** 控制台缓冲加锁读写，避免后台调用 clearObservations() 与主线程 onConsoleMessage 并发冲突。 */
    fun consoleLog(): List<ConsoleLine> = synchronized(consoleLock) { consoleLines.toList() }

    /** 网络记录在 WebView 的 IO 线程写，读要加锁。 */
    fun networkLog(): List<NetLine> = synchronized(netLock) { netLines.toList() }

    fun clearObservations() {
        synchronized(consoleLock) { consoleLines.clear() }
        synchronized(netLock) { netLines.clear() }
    }

    private fun recordConsole(level: Int, message: String, source: String, line: Int) {
        synchronized(consoleLock) {
            consoleLines.addLast(ConsoleLine(consoleLevelName(level), message, source, line))
            while (consoleLines.size > OBSERVE_CAP) consoleLines.removeFirst()
        }
    }

    private fun recordNetwork(method: String, url: String, mainFrame: Boolean) {
        if (url.isEmpty()) return
        val safeUrl = redactSensitiveQueryParams(url)
        synchronized(netLock) {
            netLines.addLast(NetLine(method, safeUrl, mainFrame))
            while (netLines.size > OBSERVE_CAP) netLines.removeFirst()
        }
    }

    private fun redactSensitiveQueryParams(url: String): String {
        val qIdx = url.indexOf('?')
        if (qIdx < 0) return url
        val hashIdx = url.indexOf('#', qIdx + 1)
        val base = url.substring(0, qIdx)
        val query = if (hashIdx >= 0) url.substring(qIdx + 1, hashIdx) else url.substring(qIdx + 1)
        val fragment = if (hashIdx >= 0) url.substring(hashIdx) else ""
        val sanitized = query.split('&').joinToString("&") { part ->
            val eq = part.indexOf('=')
            if (eq <= 0) {
                part
            } else {
                val key = part.substring(0, eq)
                if (SENSITIVE_QUERY_KEY_REGEX.containsMatchIn(key)) "$key=<redacted>" else part
            }
        }
        return "$base?$sanitized$fragment"
    }

    private fun consoleLevelName(level: Int): String = when (level) {
        ConsoleMessage.MessageLevel.ERROR.ordinal -> "error"
        ConsoleMessage.MessageLevel.WARNING.ordinal -> "warn"
        ConsoleMessage.MessageLevel.DEBUG.ordinal -> "debug"
        ConsoleMessage.MessageLevel.TIP.ordinal -> "tip"
        else -> "log"
    }

    /**
     * 承载 WebView 的窗口（弱引用，由 MainActivity 注册）。
     *
     * 【AI 专用】浏览器不再有「人类可操作页面」，WebView 直接挂在 Activity 的 DecorView
     * 上并移出可视区：既保证布局尺寸非 0（否则 JS 里元素全判不可见、点按全
     * out_of_viewport），又不遮挡界面、不抢触摸与输入法焦点。
     */
    private var hostRef: java.lang.ref.WeakReference<android.app.Activity>? = null

    val current: BrowserPage get() = page

    val isReady: Boolean get() = webView != null

    /**
     * 打开（或跳转到）一个地址。
     *
     * 先过 [BrowserSecurity.check]：非 http/https 或指向本机回环时直接返回带错误的
     * [BrowserPage]，不碰 WebView（这是第一道闸；页面内跳转由 WebViewClient 拦第二道）。
     */
    suspend fun open(
        context: Context,
        rawUrl: String,
        timeoutMs: Long = DEFAULT_PAGE_TIMEOUT_MS
    ): BrowserPage = lock.withLock { openLocked(context, rawUrl, timeoutMs) }

    private suspend fun openLocked(
        context: Context,
        rawUrl: String,
        timeoutMs: Long = DEFAULT_PAGE_TIMEOUT_MS
    ): BrowserPage {
        val check = withContext(Dispatchers.IO) { BrowserSecurity.checkResolved(rawUrl) }
        if (!check.allowed) {
            return BrowserPage(url = "", error = check.reason)
        }
        // 必须先尝试启用 loopback 代理，再创建/导航任何 WebView。启用不了不阻断加载：
        // 返回 null 表示已降级为直连，安全边界改由 BrowserSecurity 对每次导航逐请求校验。
        val proxyEndpoint = try {
            BrowserProxyController.ensureConfigured()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            // 真异常（如本地代理端口起不来）也只记录下来并继续直连，不再渲染失败页。
            AppLog.error("BrowserEngine", "启用浏览器代理时出现异常，改走直连", error)
            null
        }
        if (proxyEndpoint == null) {
            AppLog.info(
                "BrowserEngine",
                "浏览器代理未启用，走直连（依赖逐导航校验）：" +
                    (BrowserProxyController.degradedReason() ?: "未知原因")
            )
        }
        // WebView 只能在有 Looper 的线程创建，这一步必须在主线程；但结果等待不放在主线程，
        // 见下方注释（1.21.26 实测：网络不通的站点会让主线程长时间回不来，
        // 引擎层 15s 超时无法兑现，工具层只能 40s 硬中止）。
        inFlight.incrementAndGet()
        return try {
            val view = withContext(Dispatchers.Main.immediate) {
                lastError = ""
                ensure(context)
            }
            touch()
            val startedAt = System.currentTimeMillis()
            AppLog.info(
                "BrowserEngine",
                "open.start url=${check.url} timeout=${timeoutMs}ms tabs=${synchronized(tabsLock) { tabs.size }}"
            )
            val loaded = CompletableDeferred<BrowserPage>()
            var targetTab: BrowserTab? = null
            withContext(Dispatchers.Main.immediate) {
                targetTab = tabOf(view)
                if (targetTab != null) {
                    targetTab!!.pendingLoad = loaded
                } else {
                    pendingLoad = loaded
                }
                view.loadUrl(check.url)
            }
            // 在调用方线程上等：超时判定不再依赖主线程是否空闲
            val result = withTimeoutOrNull(timeoutMs) { loaded.await() }
            if (result == null) {
                // 只投递不等待——主线程可能正卡在网络栈里；按 loaded 引用核对避免误停后续新加载
                mainHandler.post {
                    val tab = tabOf(view)
                    if (tab?.pendingLoad === loaded) {
                        tab.pendingLoad = null
                        runCatching { view.stopLoading() }
                    }
                }
            }
            val cost = System.currentTimeMillis() - startedAt
            if (result != null) {
                AppLog.info(
                    "BrowserEngine",
                    "open.loaded url=${result.url} in=${cost}ms error=${result.error ?: "-"}"
                )
            } else {
                AppLog.info(
                    "BrowserEngine",
                    "open.timeout url=${check.url} in=${cost}ms timeout=${timeoutMs}ms"
                )
            }
            val tab = targetTab
            val basePage = tab?.page ?: page
            val finalPage = result ?: basePage.copy(
                error = "加载超时（${timeoutMs / 1000}s）：页面没在限定时间内 finish，可能站点过重或网络不通"
            )
            if (tab != null) {
                tab.page = finalPage
                if (activeTab === tab) orphanPage = finalPage
            } else {
                page = finalPage
            }
            finalPage
        } finally {
            inFlight.decrementAndGet()
            touch()
        }
    }

    /** 取语义树快照（YAML）。没有页面时返回可读提示，不抛异常。 */
    suspend fun snapshot(
        context: Context,
        maxChars: Int = BrowserSnapshot.DEFAULT_BUDGET
    ): String = lock.withLock {
        inFlight.incrementAndGet()
        try {
            withContext(Dispatchers.Main.immediate) {
                val view = webView
                    ?: return@withContext "还没有打开任何页面：先用 browser_read 带 url 打开一个（当前没有页面）"
                val raw = evalJs(view, BrowserScripts.SNAPSHOT)
                    ?: return@withContext "快照失败：页面没有在 ${JS_TIMEOUT_MS / 1000}s 内返回结果（可能主线程卡住，或站点 CSP 禁掉了注入脚本）"
                val rendered = BrowserSnapshot.render(
                    payload = raw,
                    fallbackUrl = page.url,
                    fallbackTitle = page.title,
                    maxChars = maxChars,
                    activeTabId = activeTabId,
                    tabs = listTabs()
                )
                page = page.copy(
                    url = view.url ?: page.url,
                    title = view.title ?: page.title,
                    canGoBack = view.canGoBack(),
                    canGoForward = view.canGoForward(),
                    lastSnapshotAt = System.currentTimeMillis()
                )
                rendered
            }
        } finally {
            inFlight.decrementAndGet()
            touch()
        }
    }

    /** 真销毁所有标签：清 ref、停加载、destroy。之后 [open] 会重建一个干净 WebView。 */
    suspend fun destroy() = lock.withLock {
        withContext(Dispatchers.Main.immediate) {
            synchronized(tabsLock) { tabs.keys.toList() }.forEach { removeTabOnMain(it) }
            synchronized(tabsLock) { tabs.clear() }
            activeTabId = 0
            orphanPage = BrowserPage()
        }
    }

    // ---- 多标签与通用脚本（1.21.28，P4/P5）----

    /** 标签概览；给 browser_read 的快照头与 browser_act 的 tab_list 用。 */
    internal fun listTabs(): List<TabInfo> = synchronized(tabsLock) {
        tabs.values.map {
            TabInfo(
                id = it.id,
                url = it.page.url,
                title = it.page.title,
                active = it.id == activeTabId,
                lastUsedAt = it.lastUsedAt
            )
        }
    }

    /** 新建标签；url 为空只开空白标签，非空则顺带打开。 */
    suspend fun newTab(context: Context, url: String): BrowserActOutcome = lock.withLock {
        inFlight.incrementAndGet()
        touch()
        try {
            if (url.isNotBlank()) {
                val precheck = withContext(Dispatchers.IO) { BrowserSecurity.checkResolved(url) }
                if (!precheck.allowed) {
                    return@withLock BrowserActOutcome(false, "load_failed", "打开失败：${precheck.reason}")
                }
            }
            val id = withContext(Dispatchers.Main.immediate) { newTabOnMain(context) }
            if (url.isBlank()) {
                val count = synchronized(tabsLock) { tabs.size }
                return@withLock BrowserActOutcome(true, "tab_new", "已新建空白标签 $id（共 $count 个）")
            }
            val opened = openLocked(context, url)
            if (opened.error.isBlank()) {
                BrowserActOutcome(true, "tab_new", "已新建标签 $id 并打开 ${opened.url}")
            } else {
                withContext(Dispatchers.Main.immediate) { removeTabOnMain(id) }
                BrowserActOutcome(false, "load_failed", "标签 $id 打开失败：" + opened.error)
            }
        } finally {
            inFlight.decrementAndGet()
            touch()
        }
    }

    /** 切到指定标签：把它的 WebView 挂回宿主，其余撤离。 */
    suspend fun switchTab(id: Int): BrowserActOutcome = lock.withLock {
        inFlight.incrementAndGet()
        touch()
        try {
            withContext(Dispatchers.Main.immediate) {
                val target = synchronized(tabsLock) { tabs[id] }
                    ?: return@withContext BrowserActOutcome(false, "tab_not_found", "没有编号为 $id 的标签")
                activeTab?.view?.takeIf { it !== target.view }?.let { detachFromHost(it) }
                activeTabId = id
                target.lastUsedAt = System.currentTimeMillis()
                target.view?.let { attachToHost(it, force = true) }
                BrowserActOutcome(true, "tab_switch", "已切到标签 $id：" + target.page.url)
            }
        } finally {
            inFlight.decrementAndGet()
            touch()
        }
    }

    /** 关一个标签；关掉当前标签时自动切到最近用过的剩余标签。 */
    suspend fun closeTab(id: Int): BrowserActOutcome = lock.withLock {
        inFlight.incrementAndGet()
        touch()
        try {
            withContext(Dispatchers.Main.immediate) {
                val exists = synchronized(tabsLock) { tabs.containsKey(id) }
                if (!exists) {
                    return@withContext BrowserActOutcome(false, "tab_not_found", "没有编号为 $id 的标签")
                }
                removeTabOnMain(id)
                val remaining = synchronized(tabsLock) { tabs.size }
                BrowserActOutcome(true, "tab_close", "已关闭标签 $id（剩 $remaining 个）")
            }
        } finally {
            inFlight.decrementAndGet()
            touch()
        }
    }

    /** 在页面里执行任意 JS 表达式/语句，结果 JSON 化后受 maxChars 截断。 */
    suspend fun evalScript(code: String, maxChars: Int = 8_000): BrowserActOutcome = act { view ->
        BrowserActParser.parse(evalJs(view, BrowserScripts.evalScript(code, maxChars)))
    }

    /** 主线程建一个标签并切为当前（必要时先按 LRU 回收后台最旧的）。 */
    private fun newTabOnMain(context: Context): Int {
        val slots = synchronized(tabsLock) {
            tabs.values.map { TabSlot(it.id, it.lastUsedAt, it.id == activeTabId) }
        }
        TabPool.pickEviction(slots)?.let { removeTabOnMain(it) }
        val view = createTabView(context)
        val tab = BrowserTab(id = nextTabId++, view = view)
        val others = synchronized(tabsLock) {
            tabs[tab.id] = tab
            tabs.values.filter { it.id != tab.id }.mapNotNull { it.view }
        }
        // 其它标签从 DecorView 撤离：多个 WebView 同时挂着会一起渲染，白吃 CPU/内存
        others.forEach { detachFromHost(it) }
        activeTabId = tab.id
        tab.lastUsedAt = System.currentTimeMillis()
        return tab.id
    }

    /** 主线程销毁一个标签；关的是当前标签就切到最近用过的那个。 */
    private fun removeTabOnMain(id: Int) {
        val tab = synchronized(tabsLock) { tabs.remove(id) } ?: return
        tab.pendingLoad?.let { deferred ->
            tab.pendingLoad = null
            // 用 complete 而不是 cancel：cancel 会把正在 await 的 open 协程一起取消
            deferred.complete(tab.page.copy(error = tab.page.error.ifBlank { "标签已关闭" }))
        }
        tab.view?.let { view ->
            (view.parent as? ViewGroup)?.removeView(view)
            runCatching {
                view.stopLoading()
                view.loadUrl("about:blank")
                view.clearHistory()
                view.destroy()
            }
        }
        tab.view = null
        if (activeTabId == id) {
            activeTabId = 0
            val next = synchronized(tabsLock) { tabs.values.maxByOrNull { it.lastUsedAt } }
            if (next != null) {
                activeTabId = next.id
                next.view?.let { v -> attachToHost(v, force = true) }
            } else {
                orphanPage = BrowserPage()
            }
        }
    }

    /** MainActivity 注册窗口宿主（Activity 重建时会再次调用，并强制重挂）。 */
    fun bindActivity(activity: android.app.Activity) {
        hostRef = java.lang.ref.WeakReference(activity)
        webView?.let { attachToHost(it, force = true) }
    }

    /**
     * Activity 销毁时解绑（1.21.29，P1.3）：清弱引用，并把各标签的 WebView 从旧 DecorView 摘下。
     *
     * 只摘不销毁——标签池与页面状态保留，Activity 重建后 [bindActivity] 会把活动标签重挂回新窗口。
     * 摘这一步不能省：DecorView 会随 Activity 一起被丢弃，还留着 WebView 挂上去就多一次跨生命周期的强引用。
     */
    fun unbindActivity(activity: android.app.Activity) {
        if (hostRef?.get() !== activity) return
        hostRef = null
        val oldDecor = activity.window?.decorView as? ViewGroup
        val views = synchronized(tabsLock) { tabs.values.mapNotNull { it.view } }
        if (views.isEmpty()) return
        mainHandler.post {
            views.forEach { view ->
                if (oldDecor != null) {
                    if (view.parent === oldDecor) oldDecor.removeView(view)
                } else {
                    (view.parent as? ViewGroup)?.removeView(view)
                }
            }
            AppLog.info("BrowserEngine", "unbind.detach views=${views.size}")
        }
    }

    // ---- 闲置回收与站点上下文（1.21.29，P2.3 / P5）----

    /** 当前页面 host（没页面或非 http/https 返回 null）；给站点放行与确认浮层用。 */
    internal fun currentHostOrNull(): String? = BrowserSiteAllowlist.hostOf(page.url)

    /** 记一次页面活动：open/act/eval/切标签都算，重置闲置计时。 */
    private fun touch() {
        lastTouchedAt = android.os.SystemClock.uptimeMillis()
        mainHandler.removeCallbacks(idleRunnable)
        mainHandler.postDelayed(idleRunnable, idleTimeoutMs)
    }

    private fun runIdleCheck() {
        val now = android.os.SystemClock.uptimeMillis()
        val busy = inFlight.get() > 0 || pendingLoad?.isActive == true
        if (shouldRecycleIdle(now, lastTouchedAt, busy, idleTimeoutMs)) {
            mainHandler.post {
                val nowOnMain = android.os.SystemClock.uptimeMillis()
                val busyOnMain = inFlight.get() > 0 || pendingLoad?.isActive == true
                if (!shouldRecycleIdle(nowOnMain, lastTouchedAt, busyOnMain, idleTimeoutMs)) return@post
                AppLog.info(
                    "BrowserEngine",
                    "idle.recycle idle=${nowOnMain - lastTouchedAt}ms tabs=${synchronized(tabsLock) { tabs.size }}"
                )
                releaseAllTabsOnMain()
            }
        } else {
            mainHandler.postDelayed(idleRunnable, minOf(IDLE_RECHECK_MS, idleTimeoutMs))
        }
    }

    /** 纯判定：不忙、确实动过、且闲置已到阈值才回收。 */
    internal fun shouldRecycleIdle(
        nowMs: Long,
        lastTouchMs: Long,
        busy: Boolean,
        timeoutMs: Long
    ): Boolean = !busy && lastTouchMs > 0L && nowMs - lastTouchMs >= timeoutMs

    /** 主线程释放全部标签：摘 view → destroy → 清池，页面状态回到空。 */
    private fun releaseAllTabsOnMain() {
        val snapshot = synchronized(tabsLock) {
            val list = tabs.values.toList()
            tabs.clear()
            list
        }
        snapshot.forEach { tab ->
            tab.pendingLoad?.cancel()
            tab.pendingLoad = null
            tab.view?.let { view ->
                (view.parent as? ViewGroup)?.removeView(view)
                runCatching { view.destroy() }
            }
            tab.view = null
        }
        activeTabId = 0
        nextTabId = 1
        orphanPage = BrowserPage()
        lastTouchedAt = 0L
    }

    /**
     * 把 WebView 挂到 DecorView：尺寸 = 屏幕，水平平移到可视区外。
     *
     * 移出屏幕仍参与布局与渲染，JS 拿到的 `clientWidth/Height` 是真实视口；
     * 同时因为不在可视区，用户看不见也点不到。
     */
    private fun attachToHost(view: WebView, force: Boolean = false) {
        runOnMain {
            if (!force && view.parent != null) return@runOnMain
            val activity = hostRef?.get() ?: return@runOnMain
            val decor = activity.window?.decorView as? ViewGroup ?: return@runOnMain
            (view.parent as? ViewGroup)?.removeView(view)
            val metrics = activity.resources.displayMetrics
            val width = metrics.widthPixels.takeIf { it > 0 } ?: 1080
            val height = metrics.heightPixels.takeIf { it > 0 } ?: 1920
            view.isFocusable = false
            view.isFocusableInTouchMode = false
            view.translationX = width.toFloat()
            runCatching { decor.addView(view, ViewGroup.LayoutParams(width, height)) }
            AppLog.info(
                "BrowserEngine",
                "attachToHost parent=${view.parent != null} size=${width}x$height"
            )
        }
    }

    /** 把非活动标签的 WebView 从 DecorView 摘下（不销毁），切回来时再挂上去。 */
    private fun detachFromHost(view: WebView) {
        runOnMain {
            (view.parent as? ViewGroup)?.removeView(view)
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensure(context: Context): WebView {
        synchronized(tabsLock) { tabs[activeTabId]?.view }?.let { return it }
        val id = newTabOnMain(context)
        return requireNotNull(synchronized(tabsLock) { tabs[id]?.view })
    }

    /** 构造并装配一个 WebView：harden + attach + 两个 client。只在主线程调用。 */
    private fun createTabView(context: Context): WebView {
        val t0 = System.currentTimeMillis()
        val view = WebView(context.applicationContext)
        AppLog.info("BrowserEngine", "ensure.ctor +${System.currentTimeMillis() - t0}ms")
        BrowserSecurity.harden(view.settings)
        // P4：target=_blank / window.open 交给 onCreateWindow 开新标签，而不是硬塞进当前实例
        view.settings.setSupportMultipleWindows(true)
        view.settings.javaScriptCanOpenWindowsAutomatically = true
        attachToHost(view)
        AppLog.info("BrowserEngine", "ensure.attached +${System.currentTimeMillis() - t0}ms size=${view.width}x${view.height}")
        view.webChromeClient = createChromeClient()
        view.webViewClient = createWebViewClient()
        return view
    }

    /** WebChromeClient：弹窗开新标签 + 控制台消息收集。只在主线程调用。 */
    private fun createChromeClient(): WebChromeClient = object : WebChromeClient() {
        override fun onCreateWindow(
            view: WebView,
            isDialog: Boolean,
            isUserGesture: Boolean,
            resultMsg: Message
        ): Boolean {
            if (!isUserGesture || lock.isLocked || inFlight.get() > 0) return false
            val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
            // 弹窗也当标签：走同一套 LRU 上限、安全策略与装配流程
            val id = newTabOnMain(view.context)
            val tabView = synchronized(tabsLock) { tabs[id]?.view } ?: return false
            transport.webView = tabView
            resultMsg.sendToTarget()
            return true
        }

        override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
            recordConsole(
                msg.messageLevel().ordinal,
                msg.message() ?: "",
                msg.sourceId() ?: "",
                msg.lineNumber()
            )
            // 返回 true 自己消费，避免刷满 logcat
            return true
        }
    }

    /**
     * WebViewClient：认证挑战、子资源/主框架安全闸、页面生命周期与错误回写。
     *
     * 全部是纯客户端回调，不依赖 `createTabView` 的局部变量（只用 `tabOf(view)` 反查 tab），
     * 因此可以整体挪出而不引入任何转发层。只在主线程调用。
     */
    private fun createWebViewClient(): WebViewClient = object : WebViewClient() {

        override fun onReceivedHttpAuthRequest(
            view: WebView,
            handler: android.webkit.HttpAuthHandler,
            host: String,
            realm: String
        ) {
            val credentials = BrowserProxyController.credentialsFor(host, realm)
            if (credentials != null) {
                handler.proceed(credentials.first, credentials.second)
            } else {
                // 不把代理口令交给目标站点或其他认证挑战。
                handler.cancel()
            }
        }

        override fun shouldInterceptRequest(
            view: WebView,
            request: WebResourceRequest
        ): WebResourceResponse? {
            val target = request.url?.toString().orEmpty()
            // 子资源（script / image / fetch / iframe 等）不会触发 shouldOverrideUrlLoading；
            // 必须在请求入口单独拦截，否则外站可借页面脚本探测本机和内网服务。
            val check = BrowserSecurity.checkResolved(target)
            recordNetwork(
                request.method ?: "GET",
                target,
                request.isForMainFrame
            )
            if (!check.allowed) {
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

        override fun shouldOverrideUrlLoading(
            view: WebView,
            request: WebResourceRequest
        ): Boolean {
            val target = request.url?.toString().orEmpty()
            // shouldOverrideUrlLoading 可能运行在主线程；这里只做快速字面量检查，
            // DNS 预检放在 shouldInterceptRequest 的 WebView 请求线程执行。
            val check = BrowserSecurity.check(target)
            if (!check.allowed) {
                // 第二道闸：页面内点链接触发的跳转同样拦掉，并记一笔给上层看
                tabOf(view)?.let { tab ->
                    tab.lastError = "已拦截页面内跳转：${check.reason}"
                    tab.page = tab.page.copy(error = tab.lastError)
                    if (request.isForMainFrame) {
                        tab.pendingLoad?.complete(tab.page)
                        tab.pendingLoad = null
                    }
                }
                return true
            }
            // target=_blank 由 onCreateWindow 接手开新标签；普通跳转留在本实例
            return false
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            tabOf(view)?.let { tab ->
                tab.lastError = ""
                tab.page = tab.page.copy(url = url.orEmpty(), title = "", error = "")
            }
        }

        override fun onPageFinished(view: WebView, url: String?) {
            val tab = tabOf(view) ?: return
            tab.page = tab.page.copy(
                url = view.url ?: url.orEmpty(),
                title = view.title.orEmpty(),
                canGoBack = view.canGoBack(),
                canGoForward = view.canGoForward(),
                error = tab.lastError
            )
            // CompletableDeferred 语义：超时后 complete 只会返回 false，不会抛
            tab.pendingLoad?.let { deferred ->
                tab.pendingLoad = null
                deferred.complete(tab.page)
            }
        }

        override fun onReceivedError(
            view: WebView,
            request: WebResourceRequest?,
            error: WebResourceError?
        ) {
            val main = request?.isForMainFrame ?: true
            if (!main) return
            val desc = error?.description?.toString().orEmpty().ifEmpty { "未知错误" }
            tabOf(view)?.let { tab ->
                tab.lastError = "加载失败：$desc (${error?.errorCode ?: 0})"
                tab.page = tab.page.copy(error = tab.lastError)
                tab.pendingLoad?.let { deferred ->
                    tab.pendingLoad = null
                    deferred.complete(tab.page)
                }
            }
        }

        /**
         * 渲染进程崩溃：返回 true 避免系统杀进程；清理复用 removeTabOnMain。
         * 注意本方法在主线程回调，removeTabOnMain 若要求主线程则直接调，否则用 post。
         */
        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
            val crashed = detail?.didCrash() == true
            AppLog.info("BrowserEngine", "渲染进程消失：crashed=$crashed url=${view?.url}")
            view?.let { tabOf(it) }?.let { tab ->
                tab.lastError = if (crashed) "渲染进程崩溃，已回收标签" else "渲染进程消失，已回收标签"
                // removeTabOnMain 在主线程执行：本回调即主线程，直接调用即可；
                // 它会统一 complete pendingLoad 并销毁 view，故此处不重复 complete。
                removeTabOnMain(tab.id)
            }
            return true
        }
    }

    /**
     * 执行 JS 并解出返回的字符串。
     *
     * `evaluateJavascript` 的回调参数是「JSON 字面量」：裸字符串带外层引号与反斜杠转义，
     * 所以先用 [JSONTokener] 解一层；解失败退回原串（快照脚本自己返回 `JSON.stringify`，
     * 即使多套一层引号，[BrowserSnapshot.render] 也能容错）。
     */
    private suspend fun evalJs(view: WebView, script: String): String? = try {
        withTimeoutOrNull(JS_TIMEOUT_MS) {
            suspendCancellableCoroutine<String?> { continuation ->
                view.evaluateJavascript(script) { value ->
                    if (continuation.isActive) {
                        continuation.resume(decodeJsString(value))
                    }
                }
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        null
    }

    private fun decodeJsString(value: String?): String? {
        if (value == null || value == "null") return null
        val text = value.trim()
        if (text.isEmpty()) return null
        return runCatching {
            when (val parsed = JSONTokener(text).nextValue()) {
                is String -> parsed
                null -> null
                else -> text
            }
        }.getOrNull() ?: text
    }

    // ---- 写操作（1.21.25，供 browser_act 用） ----

    suspend fun click(ref: String): BrowserActOutcome =
        act { view -> BrowserActParser.parse(evalJs(view, BrowserScripts.click(ref))) }

    suspend fun typeInto(ref: String, text: String, submit: Boolean): BrowserActOutcome =
        act { view -> BrowserActParser.parse(evalJs(view, BrowserScripts.typeText(ref, text, submit))) }

    suspend fun scrollPage(direction: String, pixels: Int): BrowserActOutcome =
        act { view -> BrowserActParser.parse(evalJs(view, BrowserScripts.scrollPage(direction, pixels))) }

    suspend fun goBack(): BrowserActOutcome = act { view ->
        if (!view.canGoBack()) {
            BrowserActOutcome(false, "no_history", "没有可后退的历史")
        } else {
            view.goBack()
            BrowserActOutcome(true, "back", "已后退")
        }
    }

    suspend fun goForward(): BrowserActOutcome = act { view ->
        if (!view.canGoForward()) {
            BrowserActOutcome(false, "no_history", "没有可前进的历史")
        } else {
            view.goForward()
            BrowserActOutcome(true, "forward", "已前进")
        }
    }

    /**
     * 开发者调试入口：把宿主 WebView 临时移回可视区，肉眼确认 AI 停在哪个页面。
     *
     * 只由「关于」页长按版本号触发，正常使用不会调用；没有页面时返回 false。
     */
    fun debugReveal(durationMs: Long = 10_000L): Boolean {
        val view = webView ?: return false
        runOnMain {
            val width = view.resources.displayMetrics.widthPixels.coerceAtLeast(1)
            view.translationX = 0f
            view.requestLayout()
            val weakView = WeakReference(view)
            mainHandler.postDelayed({
                val target = weakView.get()
                if (target != null && target.isAttachedToWindow) {
                    target.translationX = width.toFloat()
                }
            }, durationMs)
        }
        return true
    }

    suspend fun fillFields(fields: List<Pair<String, String>>): BrowserActOutcome =
        act { view -> BrowserActParser.parse(evalJs(view, BrowserScripts.fill(fields))) }

    suspend fun pressKey(ref: String, key: String): BrowserActOutcome =
        act { view -> BrowserActParser.parse(evalJs(view, BrowserScripts.pressKey(ref, key))) }

    suspend fun selectOption(ref: String, value: String): BrowserActOutcome =
        act { view -> BrowserActParser.parse(evalJs(view, BrowserScripts.selectOption(ref, value))) }

    /**
     * 轮询等条件出现（1.21.27）。
     *
     * 等待不能写在页面 JS 里（会被 [JS_TIMEOUT_MS] 打断），所以循环放在调用方线程：
     * 每 [WAIT_POLL_MS] 探测一次，总预算 [budgetMs]，上限 [WAIT_MAX_MS]。
     * 成功时顺手刷新 [page]，因为等待期间页面可能已跳转。
     */
    suspend fun waitFor(
        text: String,
        ref: String,
        selector: String,
        budgetMs: Long
    ): BrowserActOutcome {
        val budget = budgetMs.coerceIn(1_000L, WAIT_MAX_MS)
        val deadline = System.currentTimeMillis() + budget
        var lastMessage = "尚未探测"
        inFlight.incrementAndGet()
        touch()
        return try {
        while (true) {
            // 每轮只把锁持到「取 view + 探测一次」为止：等待期间（最长 30s）不能让锁一直不释放，
            // 否则同进程里其它 browser_* 调用会全程排队，且工具层 55s 硬超时无法自证。
            val outcome: BrowserActOutcome? = lock.withLock {
                withContext(Dispatchers.Main.immediate) {
                    val view = webView
                    if (view == null) {
                        null
                    } else {
                        page = page.copy(
                            url = view.url ?: page.url,
                            title = view.title ?: page.title,
                            canGoBack = view.canGoBack(),
                            canGoForward = view.canGoForward()
                        )
                        BrowserActParser.parse(
                            evalJs(view, BrowserScripts.waitProbe(text, ref, selector))
                        )
                    }
                }
            }
            if (outcome == null) {
                return BrowserActOutcome(
                    ok = false,
                    code = "no_page",
                    message = "还没有打开任何页面，先用 browser_read 打开"
                )
            }
            if (outcome.ok) return outcome.copy(href = outcome.href.ifEmpty { page.url })
            lastMessage = outcome.message
            if (System.currentTimeMillis() >= deadline) break
            delay(WAIT_POLL_MS)
        }
        BrowserActOutcome(
            ok = false,
            code = "timeout",
            message = "等了 ${budget}ms 条件仍未满足（最后状态：$lastMessage）",
            href = page.url
        )
        } finally {
            inFlight.decrementAndGet()
            touch()
        }
    }

    suspend fun reloadAct(): BrowserActOutcome = act { view ->
        view.reload()
        BrowserActOutcome(true, "reloaded", "已刷新")
    }

    /**
     * 截图（1.21.27）：离屏宿主临时移回可视区后 draw 成 Bitmap，落盘成 PNG 返回。
     *
     * 只读不改页面状态，失败返回 null（由工具层转成结构化错误），不抛异常。
     */
    suspend fun screenshot(context: Context): Shot? {
        val captured: Triple<Bitmap, Int, Int>? = lock.withLock {
            touch()
            inFlight.incrementAndGet()
            try {
                withContext(Dispatchers.Main.immediate) {
                    val view = webView ?: return@withContext null
                    val width = view.width
                    val height = view.height
                    if (width <= 0 || height <= 0) return@withContext null
                    val maxDim = 1440
                    val scale = if (maxOf(width, height) > maxDim) maxDim.toFloat() / maxOf(width, height) else 1f
                    val outW = (width * scale).toInt().coerceAtLeast(1)
                    val outH = (height * scale).toInt().coerceAtLeast(1)
                    val oldX = view.translationX
                    val bitmap = try {
                        view.translationX = 0f
                        view.requestLayout()
                        delay(150)
                        val target = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
                        try {
                            val canvas = Canvas(target)
                            if (scale < 1f) canvas.scale(scale, scale)
                            view.draw(canvas)
                            target
                        } catch (t: Throwable) {
                            target.recycle()
                            throw t
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        null
                    } finally {
                        view.translationX = oldX
                    }
                    bitmap?.let { Triple(it, outW, outH) }
                }
            } finally {
                inFlight.decrementAndGet()
            }
        }
        val (bitmap, outW, outH) = captured ?: return null
        val saved = try {
            withContext(Dispatchers.IO) {
                runCatching {
                    val dir = File(context.cacheDir, SHOT_DIR).apply { mkdirs() }
                    dir.listFiles { f -> f.isFile && f.name.startsWith("shot-") && f.name.endsWith(".png") }
                        ?.sortedByDescending { it.lastModified() }
                        ?.drop(19)
                        ?.forEach { runCatching { it.delete() } }
                    val file = File(dir, "shot-" + System.currentTimeMillis() + ".png")
                    val ok = FileOutputStream(file).use { out ->
                        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                    }
                    if (ok) file else {
                        runCatching { file.delete() }
                        null
                    }
                }.getOrNull()
            }
        } finally {
            bitmap.recycle()
        }
        if (saved == null) return null
        return Shot(saved.absolutePath, saved.name, outW, outH, saved.length())
    }

    /**
     * 统一包装一次写动作：串行锁 → 主线程拿 WebView → 执行 → 等页面稳定 → 刷新 [page]。
     * 结构化失败不抛异常，交由上层把 code 原样交给模型。
     */
    private suspend fun act(block: suspend (WebView) -> BrowserActOutcome): BrowserActOutcome =
        lock.withLock {
            touch()
            inFlight.incrementAndGet()
            try {
                withContext(Dispatchers.Main.immediate) {
                    val view = webView ?: return@withContext BrowserActOutcome(
                        ok = false,
                        code = "no_page",
                        message = "还没有打开任何页面，先用 browser_read 打开"
                    )
                    val outcome = try {
                        block(view)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        BrowserActOutcome(false, "exception", t.message ?: t.javaClass.simpleName)
                    }
                    settleLocked(view)
                    page = page.copy(
                        url = view.url ?: page.url,
                        title = view.title ?: page.title,
                        canGoBack = view.canGoBack(),
                        canGoForward = view.canGoForward()
                    )
                    outcome.copy(href = outcome.href.ifEmpty { page.url })
                }
            } finally {
                inFlight.decrementAndGet()
            }
        }

    /** 等页面稳定：progress 连续两次到 100 就返回，最多等 [budgetMs]。 */
    private suspend fun settleLocked(view: WebView, budgetMs: Long = 1_500L) {
        val deadline = System.currentTimeMillis() + budgetMs
        var idle = 0
        while (System.currentTimeMillis() < deadline) {
            if (view.progress >= 100) idle++ else idle = 0
            if (idle >= 2) return
            delay(120)
        }
    }
}
