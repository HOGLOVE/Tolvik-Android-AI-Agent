package com.mobileagent.net

import com.mobileagent.util.AppLog
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.Serializable

/**
 * 通用请求诊断快照（1.23.32）。
 *
 * 设计约束：
 * - **白名单字段即全部**——结构上不存在承载聊天正文、附件内容、Key 或 Authorization 的字段，
 *   从源头保证「不能直接把原始请求 JSON 写入日志」。
 * - 全 Provider 通用：由 AgentRunner 在请求构造/完成/失败三个阶段统一记录，
 *   各 Provider Adapter 不需要（也不允许）各自实现日志逻辑。
 * - requestId 贯穿同一次请求的全部阶段（built → completed/failed）；重试与换模型各产生
 *   一条新的 attempt 记录，靠 requestId + attempt 关联。
 */
@Serializable
data class RequestTraceRecord(
    /** 一次「请求链」标识：一轮 agent 循环内（含重试/换模型/降级重发）全部尝试共享。 */
    val requestId: String,
    /** 重试序号：0 = 首次尝试；换备用模型同样递增。 */
    val attempt: Int,
    /** 0 = 主模型；>0 = 备用模型槽位。 */
    val modelIndex: Int,
    /** 处理阶段：built / completed / failed。 */
    val stage: String,
    /** Provider 标识（providerId，如 openai / deepseek / kimi）；未知为 null。 */
    val provider: String? = null,
    /** 端点类型（apiPath，如 /chat/completions）；不含 host 与凭据。 */
    val endpoint: String? = null,
    val model: String = "",
    /** 最终生效的推理强度；null = 请求中省略该字段。 */
    val reasoningEffort: String? = null,
    /** 最终思考模式是否开启（reasoning_effort 是否实际下发）。 */
    val thinking: Boolean = false,
    /** 最终生效温度；null = 锁参模型省略该字段（服务端默认）。 */
    val temperature: Double? = null,
    /** 最终输出限制；null = 服务器默认。 */
    val maxTokens: Int? = null,
    val toolsPresent: Boolean = false,
    val toolCount: Int = 0,
    val stream: Boolean = false,
    val inputEstimateChars: Int = 0,
    val inputEstimateTokens: Int = 0,
    // ---- 动态预算观测（1.23.34，3.6）：白名单数值字段，不含正文/凭据 ----
    /** 最终生效的上下文窗口（tokens）；null = 未知（保守降级）。 */
    val contextWindowTokens: Int? = null,
    /** 窗口来源：user / provider / catalog / default。 */
    val windowSource: String? = null,
    /** 最终生效的输出预留（tokens）；与上下文窗口严格分离。 */
    val outputReserveTokens: Int? = null,
    /** 估算剩余输入预算（tokens）= 窗口 − 预留 − 估算输入；null = 窗口未知。 */
    val budgetRemainingTokens: Int? = null,
    // ---- 预算诊断（1.23.34 合并修复，吸收第二套口径）：分项/余量/来源，全部脱敏 ----
    /** 输入额度（tokens）= 窗口 − 输出预留 − 安全余量；null = 窗口未知。 */
    val inputBudgetTokens: Int? = null,
    /** 显式安全余量（tokens，窗口 5%）；null = 窗口未知。 */
    val safetyMarginTokens: Int? = null,
    /** 元数据逐字段来源摘要，如 `context_window=provider,max_output_tokens=catalog`。 */
    val budgetSources: String? = null,
    /** 一行预算分项估算（只含数值与来源标签，构造方保证不含正文/凭据）。 */
    val budgetSummary: String? = null,
    // ---- 团队预算闭环观测（1.23.34 最终修复，任务书 5）：全部为数值/内部枚举标签 ----
    /** 本轮原子预留申请额度（tokens）；null = 非团队预算场景。 */
    val budgetRequestedTokens: Int? = null,
    /** 本轮原子预留实际批准额度（tokens）；null = 非团队预算场景。 */
    val budgetGrantedTokens: Int? = null,
    /** 预留批准时团队在途预留总量（tokens，观测快照）；null = 非团队预算场景。 */
    val budgetInFlightTokens: Int? = null,
    /** 结算入账的 prompt tokens（settled 阶段；含失败尝试的保守估算）。 */
    val settledPromptTokens: Int? = null,
    /** 结算入账的 completion tokens（settled 阶段）。 */
    val settledCompletionTokens: Int? = null,
    /** 结算是否使用了估算 usage（Provider 未返回 usage 或含失败尝试估算）。 */
    val usageEstimated: Boolean? = null,
    /** 预留释放/结算原因（内部枚举标签：cancelled / request_failed / failed_before_send 等）。 */
    val reservationReleaseReason: String? = null,
    /** 预算拒绝原因（内部枚举标签：team_budget_exhausted / member_budget_exhausted 等）。 */
    val budgetDenialReason: String? = null,
    /** 重试次数：与 attempt 同值（0 = 首发请求）。 */
    val retryCount: Int = 0,
    // ---- 用户原始配置（与上方最终生效字段对照，用于诊断「设置没生效」类问题）----
    val userTemperature: Double? = null,
    val userThinkingLevel: String? = null,
    val userStream: Boolean? = null,
    // ---- 结果（completed/failed 阶段填充）----
    val usagePromptTokens: Int? = null,
    val usageCompletionTokens: Int? = null,
    val usageCachedTokens: Int? = null,
    val finishReason: String? = null,
    /** 错误归类：cancelled / budget / param_rejected / http_{code} / network / unknown。 */
    val errorType: String? = null,
    /** 脱敏后的短错误摘要（仅保留诊断必要信息，剥除一切凭据形态）。 */
    val errorDetail: String? = null,
    val durationMs: Long? = null,
    val atMs: Long = 0
) {
    fun render(): String = buildString {
        append("request_id=").append(requestId)
        append(" attempt=").append(attempt)
        if (modelIndex > 0) append(" model_index=").append(modelIndex)
        append(" stage=").append(stage)
        provider?.let { append(" provider=").append(it) }
        endpoint?.let { append(" endpoint=").append(it) }
        append(" model=").append(model)
        append(" reasoning_effort=").append(reasoningEffort ?: "<omitted>")
        append(" thinking=").append(thinking)
        append(" temperature=").append(temperature ?: "<omitted>")
        append(" max_tokens=").append(maxTokens ?: "<server-default>")
        append(" tools_present=").append(toolsPresent)
        append(" tool_count=").append(toolCount)
        append(" stream=").append(stream)
        append(" input_chars=").append(inputEstimateChars)
        append(" input_tokens=").append(inputEstimateTokens)
        contextWindowTokens?.let { append(" context_window=").append(it) }
        windowSource?.let { append(" window_source=").append(it) }
        outputReserveTokens?.let { append(" output_reserve=").append(it) }
        budgetRemainingTokens?.let { append(" budget_remaining=").append(it) }
        inputBudgetTokens?.let { append(" input_budget=").append(it) }
        safetyMarginTokens?.let { append(" safety_margin=").append(it) }
        budgetSources?.let { append(" budget_sources=").append(sanitizeBudgetSummary(it)) }
        budgetSummary?.let { append(" budget=").append(sanitizeBudgetSummary(it)) }
        budgetRequestedTokens?.let { append(" budget_requested=").append(it) }
        budgetGrantedTokens?.let { append(" budget_granted=").append(it) }
        budgetInFlightTokens?.let { append(" budget_in_flight=").append(it) }
        settledPromptTokens?.let { append(" settled_prompt=").append(it) }
        settledCompletionTokens?.let { append(" settled_completion=").append(it) }
        usageEstimated?.let { append(" usage_estimated=").append(it) }
        reservationReleaseReason?.let { append(" reservation_release=").append(sanitizeTraceText(it)) }
        budgetDenialReason?.let { append(" budget_denial=").append(sanitizeTraceText(it)) }
        userTemperature?.let { append(" user_temperature=").append(it) }
        userThinkingLevel?.let { append(" user_thinking=").append(it) }
        userStream?.let { append(" user_stream=").append(it) }
        usagePromptTokens?.let { append(" prompt_tokens=").append(it) }
        usageCompletionTokens?.let { append(" completion_tokens=").append(it) }
        usageCachedTokens?.let { append(" cached_tokens=").append(it) }
        finishReason?.let { append(" finish_reason=").append(it) }
        errorType?.let { append(" error_type=").append(it) }
        errorDetail?.let { append(" error_detail=").append(it) }
        durationMs?.let { append(" duration_ms=").append(it) }
    }
}

/**
 * 请求链追踪器。进程内环形缓冲最近 [CAPACITY] 条记录供诊断界面与测试读取；
 * 每条记录同时经 AppLog("trace") 输出一行渲染文本。
 *
 * 并发模型：按 requestId 隔离——同一请求链的 built/completed/failed 严格串行
 * （都发生在 requestRound 协程内），跨链并发安全由 ConcurrentHashMap 保证。
 */
internal object RequestTracer {
    private const val CAPACITY = 64
    internal const val LAST_BUILT_CAPACITY = 128

    private val recent = ArrayDeque<RequestTraceRecord>(CAPACITY)
    private val lastBuilt = object : LinkedHashMap<String, RequestTraceRecord>(LAST_BUILT_CAPACITY + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, RequestTraceRecord>?): Boolean =
            size > LAST_BUILT_CAPACITY
    }

    /** 测试注入：每条记录回调（不影响环形缓冲与日志）。 */
    @Volatile
    var sink: ((RequestTraceRecord) -> Unit)? = null

    fun newRequestId(): String = UUID.randomUUID().toString().substring(0, 8)

    fun recordBuilt(base: RequestTraceRecord) {
        synchronized(lastBuilt) { lastBuilt[key(base)] = base }
        publish(base)
    }

    /** completed/failed：以该链最近一次 built 为底本，补结果字段。 */
    fun recordCompleted(
        requestId: String,
        usage: WireUsage?,
        finishReason: String?,
        durationMs: Long
    ) {
        val base = synchronized(lastBuilt) { lastBuilt[requestId] } ?: return
        publish(
            base.copy(
                stage = "completed",
                usagePromptTokens = usage?.promptTokens,
                usageCompletionTokens = usage?.completionTokens,
                usageCachedTokens = usage?.cachedTokens,
                finishReason = finishReason,
                durationMs = durationMs,
                atMs = System.currentTimeMillis()
            )
        )
    }

    fun recordFailed(requestId: String, errorType: String, errorDetail: String? = null) {
        val base = synchronized(lastBuilt) { lastBuilt[requestId] } ?: return
        publish(
            base.copy(
                stage = "failed",
                errorType = errorType,
                errorDetail = sanitizeTraceText(errorDetail),
                atMs = System.currentTimeMillis()
            )
        )
    }

    /**
     * 预算结算阶段（1.23.34 最终修复，任务书 5）：settle/release 之后补记一条，
     * 与 built/completed 同 requestId 关联。只含数值与内部枚举标签，不含正文。
     * [releaseReason] 非空 = 预留被释放（未发送即失败/取消）或按估算结算的原因标签。
     */
    fun recordSettled(
        requestId: String,
        promptTokens: Int,
        completionTokens: Int,
        estimated: Boolean,
        releaseReason: String? = null
    ) {
        val base = synchronized(lastBuilt) { lastBuilt[requestId] } ?: return
        publish(
            base.copy(
                stage = "settled",
                settledPromptTokens = promptTokens,
                settledCompletionTokens = completionTokens,
                usageEstimated = estimated,
                reservationReleaseReason = releaseReason,
                atMs = System.currentTimeMillis()
            )
        )
    }

    /**
     * 预算拒绝（预留失败/批准额度不足最小请求）：请求未构建，没有 built 底本，
     * 直接落一条可识别的 failed 记录（errorType=budget + 拒绝原因标签）。
     */
    fun recordBudgetBlocked(requestId: String, reason: String, requestedTokens: Int) {
        publish(
            RequestTraceRecord(
                requestId = requestId,
                attempt = 0,
                modelIndex = 0,
                stage = "failed",
                errorType = "budget",
                budgetDenialReason = reason,
                budgetRequestedTokens = requestedTokens,
                atMs = System.currentTimeMillis()
            )
        )
    }

    fun recentTraces(): List<RequestTraceRecord> = synchronized(recent) { recent.toList() }

    internal fun lastBuiltSizeForTest(): Int = synchronized(lastBuilt) { lastBuilt.size }

    fun clear() {
        synchronized(recent) { recent.clear() }
        synchronized(lastBuilt) { lastBuilt.clear() }
    }

    private fun key(record: RequestTraceRecord): String = record.requestId

    private fun publish(record: RequestTraceRecord) {
        synchronized(recent) {
            if (recent.size >= CAPACITY) recent.removeFirst()
            recent.addLast(record)
        }
        sink?.invoke(record)
        AppLog.trace("trace", record.render())
    }
}

/** 错误归类（供 failed 记录与外部诊断使用）。 */
internal fun classifyRequestError(e: Throwable): String = when {
    e is java.util.concurrent.CancellationException -> "cancelled"
    e is ApiHttpException -> "http_${e.statusCode}"
    e is IOException -> "network"
    e is IllegalArgumentException && e.message?.contains("预算") == true -> "budget"
    else -> "unknown"
}

/**
 * 脱敏：剥除 Key / Bearer 形态的凭据、压缩空白并截断到 120 字符。
 * 用于 errorDetail 等自由文本字段；聊天正文按设计根本不进入快照结构。
 */
private val TRACE_BEARER_REGEX = Regex("(?i)(authorization\\s*[:=]\\s*)?(?:bearer|basic)\\s+[A-Za-z0-9+/=._-]{8,}")
private val TRACE_SK_REGEX = Regex("(?:sk-|gsk_|xai-|hf_|AIza|gh[pousr]_)[A-Za-z0-9_-]{8,}")
private val TRACE_CREDENTIAL_REGEX =
    Regex("(?i)(authorization|set-cookie|cookie|api[_-]?key|access[_-]?token|refresh[_-]?token|client[_-]?secret|password|secret|key|token)\"?\\s*[:=]\\s*(?:\"[^<\"\\r\\n]+\"|[^<\\s&#,\"]+)")
private val TRACE_WHITESPACE_REGEX = Regex("\\s+")

private fun sanitizeTraceString(raw: String?, maxLength: Int): String? {
    if (raw.isNullOrBlank()) return null
    val stripped = raw
        // 顺序敏感：先抓 [Authorization:] Bearer <token>（连标签一起替换，标签本身也不入日志），
        // 否则 sk- 规则会先吃掉 token 导致本规则漏匹配；凭据键值对的值域排除 '<'，
        // 避免二次吞掉前序规则已替换出的占位符。
        .replace(TRACE_BEARER_REGEX, "<redacted-token>")
        .replace(TRACE_SK_REGEX, "<redacted-key>")
        .replace(TRACE_CREDENTIAL_REGEX, "<redacted-credential>")
        .replace(TRACE_WHITESPACE_REGEX, " ")
        .trim()
        .take(maxLength)
    return stripped.ifBlank { null }
}

internal fun sanitizeTraceText(raw: String?): String? = sanitizeTraceString(raw, 120)

/** 端点标识脱敏：apiPath 是用户可填字段，同样过一遍凭据形态过滤。 */
internal fun sanitizeEndpoint(apiPath: String?): String? {
    val sanitized = sanitizeTraceText(apiPath) ?: return null
    return sanitized.take(60).ifBlank { null }
}

/**
 * 预算摘要脱敏：与 [sanitizeTraceText] 同一套凭据过滤，但保留更长长度
 * （预算分项串约 200–400 字符，120 截断会丢掉关键分项）。
 */
internal fun sanitizeBudgetSummary(raw: String?): String? = sanitizeTraceString(raw, 400)
