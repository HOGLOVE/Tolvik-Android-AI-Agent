package com.mobileagent.agent

import com.mobileagent.data.stats.BudgetLimits
import com.mobileagent.data.stats.BudgetPolicy
import com.mobileagent.data.stats.BudgetVerdict

/**
 * 预算超限时落进会话的用户可见提示（1.21.52）。
 *
 * 与 [WrapUpTexts] 的区别：那些是**注入给模型**的系统提示，这条是**给用户看的**，
 * 所以走 `message.content` 落库（和 FORCE_STOP_NOTICE 同一条路径）。
 * 文案里带上「已用 / 上限」，用户不用翻设置页就知道差多少；末尾给出可操作的两条路。
 */
internal fun budgetExceededNotice(
    verdict: BudgetVerdict,
    usedToday: Long,
    usedThisSession: Long,
    limits: BudgetLimits,
    usedCostUsd: Double = 0.0
): String {
    if (verdict == BudgetVerdict.OK) return ""
    // 文案按**实际命中的维度**拼，而不是按 verdict 枚举查表：
    // BOTH_EXCEEDED 既可能是「日限 + 会话」，也可能是「日限费用 + 会话」，
    // 查表写法会在后一种情况下拼出一条「今日 Token 上限 0」，用户会以为统计坏了。
    val dailyTokenHit = limits.dailyTokens > 0 && usedToday > limits.dailyTokens
    val dailyCostHit = limits.dailyCostUsd > 0 && usedCostUsd > limits.dailyCostUsd
    val sessionHit = limits.sessionTokens > 0 && usedThisSession > limits.sessionTokens
    val parts = buildList {
        if (dailyTokenHit) {
            add(
                "今日 Token 预算已用完（已用 ${BudgetPolicy.formatTokens(usedToday)} / " +
                    "上限 ${BudgetPolicy.formatTokens(limits.dailyTokens)}）"
            )
        }
        // 费用口径单列一句：用户看到「$ 数字」才知道该去改单价还是改上限。
        if (dailyCostHit) {
            add(
                "今日费用已达上限（已用 ${BudgetPolicy.formatUsd(usedCostUsd)} / " +
                    "上限 ${BudgetPolicy.formatUsd(limits.dailyCostUsd)}）"
            )
        }
        if (sessionHit) {
            add(
                "本会话 Token 预算已用完（已用 ${BudgetPolicy.formatTokens(usedThisSession)} / " +
                    "上限 ${BudgetPolicy.formatTokens(limits.sessionTokens)}）"
            )
        }
    }
    // 理论上不会空（verdict 非 OK 必然命中至少一项）；真为空说明调用方传的两个口径不一致，
    // 与其输出一句「预算已用完（）」，不如不说。
    if (parts.isEmpty()) return ""
    val advice = if (parts.size == 1 && sessionHit) {
        "可在 设置 → 高级 → Token 预算 里调整或关闭上限；也可以新开一个会话继续。"
    } else {
        "可在 设置 → 高级 → Token 预算 里调整或关闭上限；今日用量在本地自然日 0 点重置。"
    }
    return "（${parts.joinToString("，且")}，本次未向模型发起请求。$advice）"
}

/** 今日用量达到 80% 时的一次性提示（不拦截，只提醒）。 */
internal fun budgetWarningNotice(
    usedToday: Long,
    dailyLimit: Long,
    usedCostUsd: Double = 0.0,
    dailyCostLimitUsd: Double = 0.0
): String {
    val parts = buildList {
        if (dailyLimit > 0) {
            add(
                "今日 Token 用量已达 ${BudgetPolicy.formatTokens(usedToday)} / " +
                    "上限 ${BudgetPolicy.formatTokens(dailyLimit)}，约 ${(usedToday * 100.0 / dailyLimit).toInt()}%"
            )
        }
        // 只有配了费用上限才提钱：没配却报一个「$0.00」，会让用户以为哪里算错了。
        if (dailyCostLimitUsd > 0.0) {
            add(
                "今日费用已达 ${BudgetPolicy.formatUsd(usedCostUsd)} / " +
                    "上限 ${BudgetPolicy.formatUsd(dailyCostLimitUsd)}，" +
                    "约 ${(usedCostUsd * 100.0 / dailyCostLimitUsd).toInt()}%"
            )
        }
    }
    if (parts.isEmpty()) return ""
    return "（提示：${parts.joinToString("；")}。" +
        "达到上限后将不再发起模型请求，可在 设置 → 高级 → Token 预算 里调整。）"
}
