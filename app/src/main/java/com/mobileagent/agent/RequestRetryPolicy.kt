package com.mobileagent.agent

import com.mobileagent.model.AppSettings
import com.mobileagent.model.withRoleModel

/** 重试/换模型循环的下一步动作（纯函数 [nextAttempt] 的结果）。 */
internal sealed interface RetryDecision {
    /** 用当前 [modelIndex] 继续请求；[attempt] 是新的连续失败计数。 */
    data class Retry(val attempt: Int) : RetryDecision

    /** 当前模型重试耗尽，切到下一个模型（[attempt] 归零）。 */
    data class SwitchModel(val modelIndex: Int, val attempt: Int) : RetryDecision

    /** 无路可走：重新抛出原始异常。 */
    data object GiveUp : RetryDecision

    /** 已达总请求预算，不再重试（抛「已停止重试」）。 */
    data object BudgetExhausted : RetryDecision
}

/**
 * 一次 IOException 之后该怎么走（纯函数，便于单测）。
 *
 * 抽出来的原因：这段逻辑原本埋在 [AgentRunner.run] 的 390 行大循环里，重试与换备用模型
 * 的交界（`attempt >= maxRetries` 且还有下一个模型）几乎无法单独测。规则：
 * - 每发一次请求都先过总预算 [maxTotalRequests]，超了直接 BudgetExhausted（防重试风暴）；
 * - 连续失败未达 [maxRetries] → 原地重试；
 * - 达上限且还有备用模型 → 切下一个模型、尝试计数归零；
 * - 否则放弃。
 *
 * @param attempt 当前模型已连续失败的次数（首次失败前为 0）
 * @param modelIndex 当前模型下标
 * @param modelCount 可用模型数（主模型 + 备用模型，已去重）
 * @param totalRequests 已发出的请求总数（含换模型后的）
 */
internal fun nextAttempt(
    attempt: Int,
    modelIndex: Int,
    modelCount: Int,
    totalRequests: Int,
    maxRetries: Int,
    maxTotalRequests: Int
): RetryDecision {
    if (totalRequests + 1 > maxTotalRequests) return RetryDecision.BudgetExhausted
    if (attempt < maxRetries) return RetryDecision.Retry(attempt + 1)
    val hasFallback = modelIndex < modelCount - 1
    return if (hasFallback) RetryDecision.SwitchModel(modelIndex + 1, 0) else RetryDecision.GiveUp
}

/** 主模型 + 备用模型去重后的请求顺序（纯函数，便于单测）。空串视为未配置。 */
internal fun requestModels(primary: String, fallback: String): List<String> =
    listOfNotNull(
        primary.takeIf { it.isNotBlank() },
        fallback.takeIf { it.isNotBlank() }
    ).distinct()

/** 主模型与备用模型的连接设置；备用值支持 providerId@model，旧纯模型名沿用当前供应商。 */
internal fun requestModelSettings(settings: AppSettings): List<AppSettings> = buildList {
    add(settings)
    settings.fallbackModel.takeIf { it.isNotBlank() }?.let { raw ->
        add(settings.withRoleModel(raw))
    }
}.distinctBy { Triple(it.providerId, it.baseUrl.trimEnd('/'), it.model) }

// RequestChainContextBudget / resolveRequestChainContextBudget 已并入
// ContextBudgetManager.kt（1.23.34）：窗口/输出上限经统一元数据解析器取值。

/**
 * 重试退避时长（纯函数，便于单测）：指数退避 + 抖动。
 * 抖动避免多个并发子代理在同一毫秒一起重试，把供应商打成周期性尖峰。
 */
internal fun retryDelayMs(
    attempt: Int,
    base: Long = 600L,
    jitterMs: Long = 300L
): Long {
    val exp = base shl (attempt.coerceAtLeast(1) - 1).coerceAtMost(10)
    return exp + (0 until jitterMs.coerceAtLeast(1)).random()
}

/**
 * 流式中断是否属于「可重试网络中断」（A2 纯函数）。
 *
 * 只认消息文本里的通用特征，不依赖任何具体插件/供应商：
 * - `stream was reset`（上游把流掐断时的原文，如 `stream was reset: CANCEL`）
 * - `HTTP 0`（插件桥没拿到状态码时的占位，如 `上游流式 HTTP 0: …`）
 * - 常见连接中断原文（ECONNRESET / connection reset / socket hang up / unexpected end of stream）
 *
 * 「有增量不重试」由调用方判断（RequestProgress.partialCompletionChars /
 * partialReasoningChars）：已经输出了一半再重试会造成重复正文。
 */
internal fun isRetryableStreamInterruption(error: Throwable): Boolean {
    val message = error.message ?: return false
    return STREAM_INTERRUPTION_PATTERN.containsMatchIn(message)
}

private val STREAM_INTERRUPTION_PATTERN = Regex(
    "stream was reset|HTTP\\s*0\\b|ECONNRESET|connection reset|socket hang up|unexpected end of stream",
    RegexOption.IGNORE_CASE
)

/**
 * 判断异常是否属于息屏/切网/NAT 断链引起的瞬时网络中断（不含服务端 4xx/5xx 业务响应）。
 */
internal fun isTransientNetworkDrop(error: Throwable): Boolean {
    var cur: Throwable? = error
    var depth = 0
    while (cur != null && depth < 6) {
        if (cur is com.mobileagent.net.ApiHttpException) return false
        if (cur is java.net.UnknownHostException ||
            cur is java.net.ConnectException ||
            cur is java.net.SocketException ||
            cur is java.net.NoRouteToHostException ||
            cur is java.net.SocketTimeoutException
        ) {
            return true
        }
        // Conscrypt 在后台断链时偶发将底层 Broken pipe / Connection reset 包装为 SSLException 且不带 cause；
        // 排除证书校验/握手失败类不可重试异常，仅放行传输层断链文案。
        if (cur is javax.net.ssl.SSLException &&
            cur !is javax.net.ssl.SSLHandshakeException &&
            cur !is javax.net.ssl.SSLPeerUnverifiedException
        ) {
            val msg = cur.message.orEmpty()
            if (TRANSIENT_SSL_DROP_PATTERN.containsMatchIn(msg)) {
                return true
            }
        }
        cur = cur.cause
        depth++
    }
    return false
}

private val TRANSIENT_SSL_DROP_PATTERN = Regex(
    "broken pipe|connection reset|connection abort|write error|read error|unexpected end of stream|socket closed",
    RegexOption.IGNORE_CASE
)

/**
 * 按异常类型计算重试退避：纯网络瞬断（息屏唤醒/Wi-Fi 切 5G）给更宽裕的恢复窗口（~1.2s/2.4s/4.8s），
 * 其余可重试错误沿用既有 600ms 基准退避。
 */
internal fun retryDelayForErrorMs(attempt: Int, error: Throwable): Long =
    if (isTransientNetworkDrop(error)) {
        retryDelayMs(attempt, base = 1_200L, jitterMs = 400L)
    } else {
        retryDelayMs(attempt)
    }
