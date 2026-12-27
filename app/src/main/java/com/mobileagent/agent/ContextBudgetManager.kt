package com.mobileagent.agent

import com.mobileagent.model.AppSettings
import com.mobileagent.net.CapabilitySource
import com.mobileagent.net.ResolvedModelCapabilities
import com.mobileagent.net.resolveModelCapabilities
import com.mobileagent.net.resolveReasoningEffort

/**
 * 统一动态上下文预算管理（1.23.34，任务书 3.3）。
 *
 * 不另起一套预算体系：本组件是既有链路（[resolveRequestChainContextBudget] →
 * [historyBudgetChars] / [RequestBudget] / [ToolOutputBudgetLedger]）的**可追踪门面**，
 * 把「窗口从哪来、输出预留多少、各固定开销占多少、还剩多少」聚合成一份可解释的计划。
 *
 * 预算分层（与既有不变式一致，不重复预留）：
 * 1. 上下文总窗口 contextWindowTokens 与输出预留 outputReserveTokens 严格分离——
 *    max_output_tokens 只参与预留，绝不当作上下文窗口（任务书 3.3-3/4）；
 * 2. 历史回灌额度 = (窗口 − 输出预留) × 0.65 得 token 数，再按预检同一口径换算字符
 *    （[RequestBudget.contentCharsForInputTokens]，即 ×5÷2），天然给系统段/schema/回复留 35%；
 * 3. 输入总额度 inputChars 与历史额度同口径换算（1.23.36 修复 R1：此前直接 ×3，
 *    比预检宽 8%，水位用满必定撞墙），工具输出剩余预算再显式扣除
 *    系统提示词、工具 schema 与已用历史（[seedToolOutputBudget]）；
 * 4. 安全余量由三层既有机制承担：0.65 历史占比、[RequestBudget] 的 2.5 字符/token 估算系数、
 *    协议预留池（预算耗尽仍保得住最短 tool 消息）；1.23.34 合并修复后再叠加**显式**
 *    窗口 5% 安全余量（[RequestBudget.SAFETY_MARGIN_RATIO]），预检输入额度 =
 *    窗口 − 输出预留 − 安全余量。窗口未知时按 16K token 压缩窗口
 *    与 48K 字符历史保守降级，不启用输入总额度护栏。
 * 5. 输出预留与预检共用 [RequestBudget.effectiveOutputReserve]：effort 派生 →
 *    max_output_tokens 钳制 → 半窗口钳制。缺失输出限制的小窗口模型不再被固定
 *    65,536 预留误拒绝（合并计划书 4.2）。
 *
 * 主/备用模型取**最严格**口径：切到小窗口备用模型时不会沿用主模型的大预算。
 */
internal object ContextBudgetManager {

    /** 单个候选模型（主/备用）的预算解析结果，含能力来源，供观测与测试断言。 */
    data class CandidateBudget(
        val model: String,
        val providerId: String,
        val resolved: ResolvedModelCapabilities,
        /** 0 = 未知窗口（保守降级）。 */
        val windowTokens: Int,
        val outputReserveTokens: Int,
        val effectiveEffort: String?,
        /** 显式安全余量（窗口 5%）；窗口未知时 0。 */
        val safetyMarginTokens: Int = 0,
        /** 输入额度（tokens）= 窗口 − 输出预留 − 安全余量；窗口未知时 0。 */
        val inputBudgetTokens: Int = 0,
        /** 预留/余量调整原因（脱敏标签，供诊断与测试断言）。 */
        val adjustments: List<String> = emptyList()
    ) {
        val windowSource: CapabilitySource get() = resolved.sourceOf(ResolvedModelCapabilities.FIELD_CONTEXT_WINDOW)
    }

    /**
     * 一次运行的完整预算计划。[chain] 是既有消费方（裁剪/压缩/工具输出账本）的口径，
     * 其余字段是观测与解释用的分解量，全部为估算字符数，不含任何聊天正文。
     */
    data class ContextBudgetPlan(
        val chain: RequestChainContextBudget,
        val candidates: List<CandidateBudget>,
        val systemPromptChars: Int,
        val toolSchemaChars: Int,
        val nativeTraceChars: Int,
        val historyUsedChars: Int,
        /** 工具输出交付的剩余预算种子（与 [newToolOutputLedger] 同一纯函数）。 */
        val toolOutputSeed: ToolOutputBudget
    ) {
        /** 是否任一候选窗口未知（触发保守降级）。 */
        val hasUnknownWindow: Boolean get() = candidates.any { it.windowTokens <= 0 }

        // ---- token 级分项观测（吸收第二套口径）：全部由字符估算派生，不含正文 ----
        val systemTokens: Int get() = TokenBudget.estimateTokensFromCharCount(systemPromptChars)
        val toolSchemaTokens: Int get() = TokenBudget.estimateTokensFromCharCount(toolSchemaChars)
        val nativeTraceTokens: Int get() = TokenBudget.estimateTokensFromCharCount(nativeTraceChars)
        val historyUsedTokens: Int get() = TokenBudget.estimateTokensFromCharCount(historyUsedChars)

        /** 输入额度最紧的已知窗口候选；全未知时取第一个（其 inputBudgetTokens=0）。 */
        val strictestCandidate: CandidateBudget?
            get() = candidates.filter { it.windowTokens > 0 }.minByOrNull { it.inputBudgetTokens }
                ?: candidates.firstOrNull()

        /** 一行式观测输出（3.6）：只含数值与来源标签，不含 Key/正文。 */
        fun explain(): String = buildString {
            append("chain[history_chars=").append(chain.historyChars)
            append(" compression_window=").append(chain.compressionWindowTokens)
            append(" input_chars=").append(chain.inputChars).append("]")
            candidates.forEach { c ->
                append(" model=").append(c.model)
                append(" provider=").append(c.providerId)
                append(" window=").append(if (c.windowTokens > 0) c.windowTokens.toString() else "unknown")
                append("(").append(c.windowSource.name.lowercase()).append(")")
                append(" output_reserve=").append(c.outputReserveTokens)
                c.resolved.capabilities.maxOutputTokens?.let { append(" max_output=").append(it) }
                c.effectiveEffort?.let { append(" effort=").append(it) }
                append(" safety_margin=").append(c.safetyMarginTokens)
                append(" input_budget=").append(c.inputBudgetTokens)
                if (c.adjustments.isNotEmpty()) append(" reason=").append(c.adjustments.joinToString("+"))
            }
            append(" system_chars=").append(systemPromptChars)
            append(" schema_chars=").append(toolSchemaChars)
            append(" native_trace_chars=").append(nativeTraceChars)
            append(" history_used_chars(raw)=").append(historyUsedChars)
            append(" system≈").append(systemTokens)
            append(" schema≈").append(toolSchemaTokens)
            append(" native_trace≈").append(nativeTraceTokens)
            append(" history_used≈").append(historyUsedTokens)
            append(" tool_output_remaining_chars=").append(toolOutputSeed.remainingChars)
            append(" tool_output_remaining_tokens=").append(toolOutputSeed.remainingTokens)
            // 估算来源与误差策略：2.5 字符/token（含结构余量）+ 5% 窗口安全余量。
            append(" estimate=2.5chars/token+margin5%")
            if (hasUnknownWindow) append(" degraded=unknown-window")
        }
    }

    /**
     * 计算预算计划。纯函数（只读能力缓存/设置/目录），每次运行重新计算——
     * 模型切换、能力刷新、用户改窗口后下一次运行自动生效，无粘性状态。
     */
    fun plan(
        settings: AppSettings,
        systemPromptChars: Int = 0,
        toolSchemaChars: Int = 0,
        nativeTraceChars: Int = 0,
        historyUsedChars: Int = 0
    ): ContextBudgetPlan {
        val candidates = requestModelSettings(settings).map { candidate ->
            val resolved = resolveModelCapabilities(candidate)
            val capabilities = resolved.capabilities
            val window = capabilities.contextWindowTokens?.takeIf { it > 0 } ?: 0
            val effectiveEffort = resolveReasoningEffort(candidate.model, candidate.thinkingLevel.wireValue, capabilities)
            val effortReserve = RequestBudget.outputReserveFor(effectiveEffort)
            val maxOutput = capabilities.maxOutputTokens?.takeIf { it > 0 }
            // 与预检（RequestBudget.estimate）同一钳制函数：effort → max_output → 半窗口。
            val reserve = RequestBudget.effectiveOutputReserve(window, maxOutput, effortReserve)
            val adjustments = mutableListOf<String>()
            if (window <= 0) adjustments += "window_unknown_legacy_fallback"
            if (maxOutput != null && effortReserve.coerceIn(0, RequestBudget.MAX_OUTPUT_RESERVE) > maxOutput) {
                adjustments += "output_reserve_capped_by_max_output"
            }
            val afterModelCap = maxOutput?.let { minOf(it, effortReserve.coerceIn(0, RequestBudget.MAX_OUTPUT_RESERVE)) }
                ?: effortReserve.coerceIn(0, RequestBudget.MAX_OUTPUT_RESERVE)
            if (window > 0 && afterModelCap > (window * RequestBudget.MAX_OUTPUT_RESERVE_RATIO).toInt().coerceAtLeast(1)) {
                // 1.23.36：比例从「半窗」改为「四分之一窗」，标签同步改名以便日志可读。
                adjustments += "output_reserve_capped_by_window_ratio"
            }
            val safetyMargin = if (window > 0) (window * RequestBudget.SAFETY_MARGIN_RATIO).toInt() else 0
            CandidateBudget(
                model = candidate.model,
                providerId = candidate.providerId,
                resolved = resolved,
                windowTokens = window,
                outputReserveTokens = reserve,
                effectiveEffort = effectiveEffort,
                safetyMarginTokens = safetyMargin,
                inputBudgetTokens = if (window > 0) (window - reserve - safetyMargin).coerceAtLeast(0) else 0,
                adjustments = adjustments
            )
        }
        val chain = chainBudget(candidates.map { it.windowTokens to it.outputReserveTokens })
        return ContextBudgetPlan(
            chain = chain,
            candidates = candidates,
            systemPromptChars = systemPromptChars.coerceAtLeast(0),
            toolSchemaChars = toolSchemaChars.coerceAtLeast(0),
            nativeTraceChars = nativeTraceChars.coerceAtLeast(0),
            historyUsedChars = historyUsedChars.coerceAtLeast(0),
            toolOutputSeed = seedToolOutputBudget(
                historyUsedChars = historyUsedChars,
                historyBudgetChars = chain.historyChars,
                inputChars = chain.inputChars,
                systemChars = systemPromptChars,
                toolSchemaChars = toolSchemaChars
            )
        )
    }
}

/** 主/备用模型共用的上下文预算；未知窗口按 48K 字符历史与约 16K token 窗口保守处理。 */
internal data class RequestChainContextBudget(
    val historyChars: Int,
    val compressionWindowTokens: Int,
    /**
     * 整段**输入**的字符额度（窗口 − 输出预留，经 [RequestBudget.contentCharsForInputTokens]
     * 换算），取请求链最严值。
     * 0 = 窗口未知。用于工具输出剩余预算的第二条护栏：显式扣除系统提示词与工具 schema
     * 占用（任务书 Batch 2.3），与只按 0.65 派生的 [historyChars] 不重复预留。
     *
     * 1.23.36：换算必须与预检同口径（2.5 字符/token，结构余量已内建），否则本额度会比
     * 预检实际允许值宽 8%，导致「账上还有余量、预检已经超限」。
     */
    val inputChars: Int = 0
)

/**
 * 请求链预算（既有入口，1.23.34 起经统一元数据解析器取窗口/输出上限）：
 * 用户配置 > Provider 元数据 > 内置目录 > 保守默认；主/备模型取最严格值。
 */
internal fun resolveRequestChainContextBudget(settings: AppSettings): RequestChainContextBudget =
    ContextBudgetManager.plan(settings).chain

/** 由 (窗口, 输出预留) 候选对推导请求链预算；与候选解析分离，便于单测边界条件。 */
internal fun chainBudget(candidates: List<Pair<Int, Int>>): RequestChainContextBudget {
    val hasUnknownWindow = candidates.any { it.first <= 0 }
    val knownWindows = candidates.map { it.first }.filter { it > 0 }
    val compressionWindow = (knownWindows + if (hasUnknownWindow) listOf(16_000) else emptyList())
        .minOrNull() ?: 0
    // 输入额度：窗口未知时返回 0（= 不启用第二条护栏，安全降级到历史字符预算）。
    // 1.23.36 修复（R1）：字符换算必须与预检同一口径（×3÷SAFETY_FACTOR）。
    // 此前直接 (window-reserve)×3，比预检宽 8%，水位用满时必然被预检拒绝。
    val inputChars = if (hasUnknownWindow || candidates.isEmpty()) {
        0
    } else {
        candidates.minOf { (window, reserve) ->
            RequestBudget.contentCharsForInputTokens((window - reserve).coerceAtLeast(0))
        }
    }
    return RequestChainContextBudget(
        historyChars = strictestHistoryBudgetChars(candidates),
        compressionWindowTokens = compressionWindow,
        inputChars = inputChars
    )
}