package com.mobileagent.agent

import com.mobileagent.model.ThinkingLevel
import com.mobileagent.net.ModelCapabilities
import com.mobileagent.net.WireToolCall
import com.mobileagent.net.WireUsage
import com.mobileagent.net.resolveReasoningEffort

/**
 * 一轮模型调用的归一化结果。
 *
 * 从 AgentRunner 抽出的无状态数据类：RoundExecutor / ToolExecutionEngine 及多处单测共用，
 * 不依赖任何 ViewModel / DAO /协程作用域，可独立演化。
 */
internal data class RoundOutcome(
    val content: String,
    val toolCalls: List<WireToolCall>,
    val finishReason: String? = null,
    val usage: WireUsage? = null,
    val reasoning: String? = null,
    val reasoningMs: Long? = null,
    val firstTokenMs: Long? = null,
    val durationMs: Long? = null,
    val serverToolCallsJson: String? = null,
    val annotationsJson: String? = null
)

/**
 * 预算超限时自动降档：返回比当前思考档位弱一级、且模型实际可用的档位。
 *
 * 降档链 max→high→medium→low，只降一档（不循环降到底）。模型声明了
 * [ModelCapabilities.supportedEfforts] 时只在声明的档位里挑（取严格更弱的最近一档）；
 * 未声明时按通用档位表。候选还要经 [resolveReasoningEffort] 复核：模型族规则
 * （如 kimi-k3 / DeepSeek Flash 的 medium→high）把候选映射回原档或更高档时，
 * 等于没降，继续向下找。当前已是最低档（low / minimal / none）或无档位时返回 null。
 */
internal fun nextLowerReasoningEffort(
    effort: String?,
    model: String,
    capabilities: ModelCapabilities?
): String? {
    if (effort.isNullOrBlank()) return null
    val currentRank = effortRank(effort) ?: return null
    // 最低档不再降：再降等于关闭思考，超出「降一档」的范围。
    if (currentRank <= EFFORT_RANK_LOW) return null
    val supported = capabilities?.supportedEfforts
        ?.map { it.trim().lowercase() }
        ?.filter { it.isNotBlank() }
        ?.distinct()
        .orEmpty()
    // 候选按强度从高到低排：声明了 supportedEfforts 就只在其中挑，否则用通用档位表。
    val candidates = if (supported.isNotEmpty()) {
        supported.filter { effortRank(it) != null }
            .sortedByDescending { effortRank(it) ?: 0 }
    } else {
        listOf("max", "high", "medium", "low")
    }
    for (candidate in candidates) {
        val candidateRank = effortRank(candidate) ?: continue
        if (candidateRank >= currentRank) continue
        val resolved = resolveReasoningEffort(model, candidate, capabilities) ?: continue
        val resolvedRank = effortRank(resolved) ?: continue
        // 族规则把候选映射回原档位或更高档（降了等于没降），继续向下找。
        if (resolvedRank >= currentRank) continue
        return resolved
    }
    return null
}

private const val EFFORT_RANK_LOW = 1

private fun effortRank(effort: String): Int? = when (effort.trim().lowercase()) {
    "none" -> 0
    "low", "minimal" -> 1
    "medium" -> 2
    "high" -> 3
    "max", "maximum" -> 4
    else -> null
}

/**
 * 把 wire 上的 reasoning effort 串映射回会话可持久化的 [ThinkingLevel]。
 *
 * 超限降档后要把「已降到哪一档」写进会话的 `thinkingOverride`，但 wire 值是模型族
 * 解析后的结果（可能是 `minimal` / `maximum` 这类别名），而 [ThinkingLevel] 只有
 * OFF/LOW/MEDIUM/HIGH/MAX 五档。映射不出来的值返回 null——宁可不写覆盖，也不写一个
 * 还原时会被 [SessionOverride.of] 当未知值丢掉的字符串。
 */
internal fun thinkingLevelForWireEffort(effort: String?): ThinkingLevel? = when (effort?.trim()?.lowercase()) {
    "none" -> ThinkingLevel.OFF
    "low", "minimal" -> ThinkingLevel.LOW
    "medium" -> ThinkingLevel.MEDIUM
    "high" -> ThinkingLevel.HIGH
    "max", "maximum" -> ThinkingLevel.MAX
    else -> null
}
