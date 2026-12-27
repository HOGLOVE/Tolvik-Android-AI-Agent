package com.mobileagent.browser

import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import com.mobileagent.util.AppLog
import java.util.concurrent.Executor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Installs the loopback proxy before any BrowserEngine WebView is created or navigated.
 *
 * 策略是「优先强制代理，不支持时降级直连」：能装上 PROXY_OVERRIDE 时把全部流量压到回环代理，
 * 由代理侧做鉴权；当前系统 WebView 不支持该特性、应用超时或应用失败时不再 fail-closed 阻断页面，
 * 而是降级为直连，改由 [BrowserSecurity] 对每一次导航做逐请求校验。
 * 降级原因会被记住（[degraded] / [degradedReason]），进程内后续调用直接走快速路径并记录日志，
 * 不做反复重试。
 */
internal object BrowserProxyController {
    private const val APPLY_TIMEOUT_MS = 10_000L
    private const val TAG = "BrowserProxy"
    private val mutex = Mutex()
    private val directExecutor = Executor { command -> command.run() }

    @Volatile private var proxy: LoopbackBrowserProxy? = null
    @Volatile private var endpoint: LoopbackBrowserProxy.Endpoint? = null

    /** 非 null 表示本进程内已放弃代理、退化为直连，内容是当时的失败原因。 */
    @Volatile private var degradedCause: String? = null

    /**
     * 尝试启用强制代理。
     *
     * @return 非 null = 代理已启用，调用方需继续并依赖代理鉴权；
     *         null = 已降级为直连（WebView 不支持 PROXY_OVERRIDE / 应用超时 / 应用失败），
     *         调用方应照常加载页面，安全边界改由逐导航校验承担。本方法不抛代理相关异常。
     */
    suspend fun ensureConfigured(): LoopbackBrowserProxy.Endpoint? = mutex.withLock {
        endpoint?.let { return@withLock it }
        degradedCause?.let { reason ->
            AppLog.info(TAG, "代理此前已降级为直连，跳过重试：$reason")
            return@withLock null
        }
        val now = System.currentTimeMillis()
        if (now < transientRetryAfterMs) {
            AppLog.info(TAG, "代理处于瞬时退避窗口内，暂以直连继续（${transientRetryAfterMs - now}ms 后重试）")
            return@withLock null
        }
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            degrade("当前系统 WebView 不支持 PROXY_OVERRIDE 特性", null)
            return@withLock null
        }

        val candidate = LoopbackBrowserProxy()
        val candidateEndpoint = try {
            candidate.start()
        } catch (cancelled: CancellationException) {
            candidate.close()
            throw cancelled
        } catch (error: Throwable) {
            candidate.close()
            degradeTransient("启动本地代理失败，暂以直连继续：${error.message ?: error::class.simpleName}", error)
            return@withLock null
        }

        try {
            val config = ProxyConfig.Builder()
                .addProxyRule(candidateEndpoint.authority)
                // WebView 默认会隐式绕过 localhost/link-local URL；关闭该规则，避免出现隐式直连例外。
                .removeImplicitRules()
                .build()
            // 规则被系统改写（多出绕过项等）视为代理不可靠：同样降级直连，而不是抛异常阻断加载。
            if (config.proxyRules.size != 1 || config.bypassRules.isNotEmpty()) {
                candidate.close()
                degrade(
                    "代理配置包含额外规则或绕过项（rules=${config.proxyRules.size}, bypass=${config.bypassRules.size}），放弃代理",
                    null
                )
                return@withLock null
            }
            withTimeout(APPLY_TIMEOUT_MS) {
                suspendCancellableCoroutine<Unit> { continuation ->
                    try {
                        ProxyController.getInstance().setProxyOverride(
                            config,
                            directExecutor,
                            Runnable {
                                if (continuation.isActive) continuation.resume(Unit)
                            }
                        )
                    } catch (error: Throwable) {
                        if (continuation.isActive) continuation.resumeWithException(error)
                    }
                }
            }
            proxy = candidate
            endpoint = candidateEndpoint
            candidateEndpoint
        } catch (error: Throwable) {
            // 超时/取消时 Chromium 可能随后才应用刚才的 setProxyOverride：
            // 若立即 close 端口会把全进程 WebView 流量导进死端口；先发起 clearProxyOverride 并在回调中关端口。
            if (error is TimeoutCancellationException || error is CancellationException) {
                val clearedAsync = if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
                    runCatching {
                        ProxyController.getInstance().clearProxyOverride(
                            directExecutor,
                            Runnable { runCatching { candidate.close() } }
                        )
                        true
                    }.getOrDefault(false)
                } else {
                    false
                }
                if (!clearedAsync) runCatching { candidate.close() }
                if (error is TimeoutCancellationException) {
                    degradeTransient("WebView 代理配置超时（${APPLY_TIMEOUT_MS}ms）", error)
                    return@withLock null
                }
                throw error
            }
            candidate.close()
            degradeTransient(
                "WebView 代理配置失败：${error.javaClass.simpleName}: ${error.message ?: "无消息"}",
                error
            )
            return@withLock null
        }
    }

    @Volatile
    private var transientRetryAfterMs: Long = 0L

    /** 记录永久降级原因（仅用于明确不支持 PROXY_OVERRIDE 或系统改写规则的场景）。 */
    private fun degrade(reason: String, error: Throwable?) {
        if (degradedCause == null) degradedCause = reason
        AppLog.error(TAG, "未启用强制代理，已降级为直连（依赖逐导航安全校验）：$reason", error)
    }

    /** 瞬时故障（如启动超时/IO 抖动）只做短时退避，不永久锁死直连模式。 */
    private fun degradeTransient(reason: String, error: Throwable?) {
        transientRetryAfterMs = System.currentTimeMillis() + 30_000L
        AppLog.error(TAG, "代理瞬时不可用，30s 后将重试（本次暂走逐导航安全校验）：$reason", error)
    }

    /** Returns credentials only for the exact active proxy authority and realm. */
    fun credentialsFor(challengeHost: String, challengeRealm: String): Pair<String, String>? {
        val active = endpoint ?: return null
        if (!BrowserProxyAuthPolicy.matches(active.authority, BROWSER_PROXY_AUTH_REALM, challengeHost, challengeRealm)) {
            return null
        }
        return active.username to active.password
    }

    /** Intended for deterministic tests; production proxy remains process-scoped. */
    internal fun isConfigured(): Boolean = endpoint != null

    /** 本进程是否已退化为直连。 */
    internal fun degraded(): Boolean = degradedCause != null

    /** 降级原因；未降级时为 null。 */
    internal fun degradedReason(): String? = degradedCause
}
