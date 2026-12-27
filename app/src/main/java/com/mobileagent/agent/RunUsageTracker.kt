package com.mobileagent.agent

import com.mobileagent.data.db.MessageDao
import com.mobileagent.data.db.TokenStatDao
import com.mobileagent.data.stats.StatsSummary
import com.mobileagent.data.stats.TokenStats
import com.mobileagent.model.AppSettings
import com.mobileagent.model.ProviderPreset
import com.mobileagent.model.TokenStatEntity
import com.mobileagent.net.WireUsage
import com.mobileagent.util.AppLog
import kotlinx.coroutines.CancellationException

/**
 * 单次 Agent 运行的 Token 用量结算、统计落库、前缀缓存诊断与日/会话预算查询。
 *
 * 从 `AgentRunner` 抽出，使主循环聚焦在状态机编排上，与统计/预算 I/O 职责解耦。
 */
internal class RunUsageTracker(
    private val tokenStatDao: TokenStatDao,
    private val messageDao: MessageDao,
    private val clock: () -> Long,
    private val persistRoundMeta: suspend (Long, RoundOutcome) -> Unit
) {
    /**
     * 结算本轮的真实或估算用量：发射用量事件、结算预算账本、写入 token 统计、
     * 观测前缀缓存命中，并落库本轮消息元数据。返回本轮结算后的累计 (runUsedTokens, runOutputTokens)。
     */
    suspend fun settleRoundUsage(
        outcome: RoundOutcome,
        progress: RequestProgress,
        budgetGate: BudgetGate?,
        wireHistory: MutableList<HistoryItem>,
        systemPromptChars: Int,
        toolSchemaCharsForBudget: Int,
        budgetLedger: BudgetLedger,
        settings: AppSettings,
        assistantMessageId: Long,
        prefixCacheWatcher: PrefixCacheWatcher,
        runUsedTokens: Int,
        runOutputTokens: Int,
        traceRequestId: String,
        emitUsage: suspend (Int, Int) -> Unit,
        sessionId: Long? = null,
        isWarmRound: Boolean = false
    ): Pair<Int, Int> {
        val providerUsage = outcome.usage
        val retryPromptEstimate = progress.estimatedSpentPromptTokens
        val retryCompletionEstimate = progress.estimatedSpentCompletionTokens
        val usageEstimated = (providerUsage == null && budgetGate != null) ||
            retryPromptEstimate > 0 || retryCompletionEstimate > 0
        val effectivePromptTokens: Int
        val effectiveCompletionTokens: Int
        when {
            providerUsage != null -> {
                effectivePromptTokens = providerUsage.promptTokens + retryPromptEstimate
                effectiveCompletionTokens = providerUsage.completionTokens + retryCompletionEstimate
            }
            budgetGate != null -> {
                effectivePromptTokens = estimateRoundInputTokens(wireHistory, systemPromptChars, toolSchemaCharsForBudget) + retryPromptEstimate
                val completionChars = outcome.content.length +
                    outcome.toolCalls.sumOf { it.function.arguments.length.toLong() }
                effectiveCompletionTokens = (completionChars / 3).coerceAtMost(Int.MAX_VALUE.toLong()).toInt() + retryCompletionEstimate
                AppLog.info(
                    "budget",
                    "usage_source=estimated prompt≈$effectivePromptTokens completion≈$effectiveCompletionTokens（Provider 未返回 usage，按 3 字符/token 保守估算）"
                )
            }
            else -> {
                effectivePromptTokens = 0
                effectiveCompletionTokens = 0
            }
        }
        emitUsage(effectivePromptTokens, effectiveCompletionTokens)
        val newRunUsedTokens = runUsedTokens + effectivePromptTokens + effectiveCompletionTokens
        val newRunOutputTokens = runOutputTokens + effectiveCompletionTokens
        budgetLedger.settle(
            promptTokens = effectivePromptTokens,
            completionTokens = effectiveCompletionTokens,
            estimated = usageEstimated,
            traceRequestId = traceRequestId
        )
        recordTokenStat(
            settings = settings,
            model = progress.usedModel,
            usage = outcome.usage,
            retries = progress.attempt,
            ok = true,
            isWarmRound = isWarmRound
        )
        outcome.usage?.let { usage ->
            if (prefixCacheWatcher.observe(usage.promptTokens, usage.cachedTokens, usage.cacheCreationTokens)) {
                val changed = prefixCacheWatcher.lastChangedSegments
                val detail = if (changed.isNotEmpty()) {
                    "changed=$changed"
                } else {
                    "历史前缀可能已被裁动"
                }
                val breakSummary = "model=${progress.usedModel} prompt=${usage.promptTokens} $detail"
                PrefixCacheWatcher.recordBreakDiagnostic(sessionId, breakSummary)
                AppLog.info(
                    "cache",
                    "前缀缓存疑似破裂：连续 ${prefixCacheWatcher.zeroHitStreak} 轮大 prompt 全未命中（$breakSummary）"
                )
            } else if (prefixCacheWatcher.lastSharpDrop) {
                val changed = prefixCacheWatcher.lastChangedSegments
                val detail = if (changed.isNotEmpty()) {
                    "changed=$changed"
                } else {
                    "历史前缀或服务端缓存桶可能已变化"
                }
                val rate = prefixCacheWatcher.lastCacheHitRate?.let { String.format(java.util.Locale.US, "%.1f%%", it * 100f) } ?: "—"
                val dropSummary = "model=${progress.usedModel} prompt=${usage.promptTokens} cached=${usage.cachedTokens} rate=$rate $detail"
                PrefixCacheWatcher.recordBreakDiagnostic(sessionId, dropSummary)
                AppLog.info("cache", "前缀缓存命中骤降（$dropSummary）")
            }
        }
        persistRoundMeta(assistantMessageId, outcome)
        return Pair(newRunUsedTokens, newRunOutputTokens)
    }

    /** 记录一次请求的 token 用量：供应商不回 usage 时 token 为 0，次数仍有效。 */
    suspend fun recordTokenStat(
        settings: AppSettings,
        model: String,
        usage: WireUsage?,
        retries: Int,
        ok: Boolean,
        isWarmRound: Boolean = false
    ) {
        try {
            tokenStatDao.insert(
                TokenStatEntity(
                    createdAt = clock(),
                    providerId = settings.providerId,
                    providerName = ProviderPreset.byId(settings.providerId).displayName,
                    model = model,
                    promptTokens = usage?.promptTokens ?: 0,
                    completionTokens = usage?.completionTokens ?: 0,
                    cachedTokens = usage?.cachedTokens ?: 0,
                    retries = retries,
                    ok = ok,
                    cacheCreationTokens = usage?.cacheCreationTokens ?: 0,
                    isWarmRound = isWarmRound
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.error("agent", "token 统计写入失败：${e.message ?: e::class.simpleName}")
        }
    }

    /** 今日用量明细（读失败按全 0 处理，不误拦主流程）。 */
    suspend fun usedTodaySummary(): StatsSummary = try {
        TokenStats.summarize(tokenStatDao.since(TokenStats.dayStart(clock())))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        AppLog.error("agent", "读取今日 token 用量失败，按 0 处理：${e.message ?: e::class.simpleName}")
        StatsSummary(0, 0, 0, 0, 0, 0, 0)
    }

    /** 本会话已用 token（SQL 聚合，读失败按 0 处理）。 */
    suspend fun usedTokensThisSession(sessionId: Long): Long = try {
        messageDao.sumTokensBySession(sessionId)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        AppLog.error("agent", "读取本会话 token 用量失败，按 0 处理：${e.message ?: e::class.simpleName}")
        0L
    }
}
