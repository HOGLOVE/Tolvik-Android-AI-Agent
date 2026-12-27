package com.mobileagent.data.stats

import java.util.Locale

/**
 * 预算上限（1.21.52，1.23.44 增加费用维度）。
 *
 * 各维度独立：**0 表示不限**。默认全 0，即老用户升级后行为完全不变——
 * 预算是个 opt-in 的护栏，不该因为一次升级突然开始拦人。
 *
 * 为什么在 token 之外再加费用：token 是供应商口径，用户真正关心的是钱。
 * 同一个 token 数在不同模型上差几十倍，只按 token 设限，用户得先自己换算。
 *
 * @param dailyTokens 每日上限（按本地日切分，口径同 [TokenStats.dayStart]）
 * @param sessionTokens 每会话上限（口径是「该会话累计已用」，不是「单次请求」）
 * @param dailyCostUsd 每日费用上限（美元；按设置里的输入/输出单价折算，未填单价时不生效）
 */
data class BudgetLimits(
    val dailyTokens: Long = 0,
    val sessionTokens: Long = 0,
    val dailyCostUsd: Double = 0.0
) {
    /** 全部上限都没配：调用方可以整段跳过用量查询，省掉两次 DB 读。 */
    val isUnlimited: Boolean
        get() = dailyTokens <= 0 && sessionTokens <= 0 && dailyCostUsd <= 0.0
}

/**
 * 预算判定结果。多个上限同时命中时单独给一档，界面与提示文案才能说清是哪个卡住了。
 *
 * [DAILY_COST_EXCEEDED] 与 [DAILY_EXCEEDED] 分开：两者的修复动作不同
 * （前者要么调单价口径、要么调费用上限；后者要调 token 上限），
 * 提示文案必须能指对地方。
 */
enum class BudgetVerdict {
    OK,
    DAILY_EXCEEDED,
    SESSION_EXCEEDED,
    DAILY_COST_EXCEEDED,
    BOTH_EXCEEDED
}

/**
 * Token 预算判定：纯函数，不碰 DB / 不碰 Android，便于 JVM 单测。
 *
 * 判定口径刻意用 `>` 而不是 `>=`：**刚好用满上限不算超**。
 * 原因是预算检查发生在「发起下一次请求之前」，而 `used` 是**已经发生**的消耗——
 * 若把 `used == limit` 判成超限，用户设了 100k 却在正好 100k 时被拦，
 * 会得到「一分额度都没超却不让用」的观感。真正该拦的是「已经花超了」。
 */
object BudgetPolicy {

    /** 达到上限的这个比例时给一次性提示（不拦截）。 */
    const val WARN_RATIO: Double = 0.8

    /**
     * 判定当前是否超限。
     *
     * @param usedToday 今日已用 token（含缓存命中部分，与统计页口径一致）
     * @param usedThisSession 本会话已用 token
     * @param usedCostUsd 今日已发生费用（美元）；未配置单价时由调用方传 0
     */
    fun evaluate(
        usedToday: Long,
        usedThisSession: Long,
        limits: BudgetLimits,
        usedCostUsd: Double = 0.0
    ): BudgetVerdict {
        val dailyTokenHit = limits.dailyTokens > 0 && usedToday > limits.dailyTokens
        val dailyCostHit = limits.dailyCostUsd.isFinite() && usedCostUsd.isFinite() &&
            limits.dailyCostUsd > 0.0 && usedCostUsd > limits.dailyCostUsd
        val sessionHit = limits.sessionTokens > 0 && usedThisSession > limits.sessionTokens
        return when {
            sessionHit && (dailyTokenHit || dailyCostHit) -> BudgetVerdict.BOTH_EXCEEDED
            sessionHit -> BudgetVerdict.SESSION_EXCEEDED
            // token 与费用同时超时只报 token：它是更硬的计量口径，
            // 费用是根据 token 折算出来的，先让用户看到根因。
            dailyTokenHit -> BudgetVerdict.DAILY_EXCEEDED
            dailyCostHit -> BudgetVerdict.DAILY_COST_EXCEEDED
            else -> BudgetVerdict.OK
        }
    }

    /**
     * 今日用量是否已达提示阈值（默认 80%）。
     *
     * 只对**每日**上限生效：会话上限是「这一轮任务还能做多久」，用满了直接拦即可，
     * 中途提示「快用完了」只会干扰正在进行的任务。日限是跨会话的，值得提前告知。
     *
     * 未配置日限（0）时恒为 false；[warnRatio] 非正数时也返回 false（关掉提示）。
     */
    fun shouldWarn(
        usedToday: Long,
        limits: BudgetLimits,
        warnRatio: Double = WARN_RATIO
    ): Boolean {
        if (limits.dailyTokens <= 0) return false
        if (!warnRatio.isFinite() || warnRatio <= 0.0) return false
        val threshold = (limits.dailyTokens.toDouble() * warnRatio).toLong()
        return usedToday >= threshold
    }

    /**
     * 费用是否已达提示阈值。与 [shouldWarn] 同一口径，只对每日费用上限生效。
     * 未配置单价时 [usedCostUsd] 恒为 0，这里自然返回 false。
     */
    fun shouldWarnCost(
        usedCostUsd: Double,
        limits: BudgetLimits,
        warnRatio: Double = WARN_RATIO
    ): Boolean {
        if (!limits.dailyCostUsd.isFinite() || limits.dailyCostUsd <= 0.0) return false
        if (!usedCostUsd.isFinite() || !warnRatio.isFinite() || warnRatio <= 0.0) return false
        return usedCostUsd >= limits.dailyCostUsd * warnRatio
    }

    /**
     * 金额格式化（**只出数字与符号，不出自然语言**，文案由调用方拼）。
     *
     * 小额保留 4 位：单次对话常常只花几厘钱，统一两位会显示成 $0.00，
     * 用户会以为统计坏了。
     */
    fun formatUsd(value: Double): String {
        val v = if (value.isFinite()) value.coerceAtLeast(0.0) else 0.0
        return if (v > 0.0 && v < 0.01) {
            String.format(Locale.US, "$%.4f", v)
        } else {
            String.format(Locale.US, "$%.2f", v)
        }
    }

    /**
     * 把用量格式化成界面能直接用的数字串（**不含任何自然语言**，文案由 UI 层拼）。
     *
     * - `limit <= 0`：只给已用值，调用方自己接「不限」；
     * - 否则 `已用 / 上限`。
     *
     * 数字压缩口径与 [TokenStats.formatTokens] 一致（1.2k / 3.4M），
     * 这样预算页和统计页的同一个数字长得一样。此处不直接复用是为了让本文件零依赖。
     */
    fun formatUsage(used: Long, limit: Long): String =
        if (limit <= 0) formatTokens(used) else "${formatTokens(used)} / ${formatTokens(limit)}"

    /** 1234 → 1.2k；1_234_567 → 1.2M；负数按 0 处理（用量不可能是负的）。 */
    fun formatTokens(value: Long): String {
        val v = value.coerceAtLeast(0L)
        return when {
            v >= 1_000_000 -> String.format(Locale.US, "%.1fM", v / 1_000_000.0)
            v >= 1_000 -> String.format(Locale.US, "%.1fk", v / 1_000.0)
            else -> v.toString()
        }
    }

    /** 输入框能接受的上限值：再大没有实际意义，还能挡住手滑多打几位导致的溢出。 */
    const val MAX_LIMIT_INPUT: Long = 1_000_000_000_000L

    /**
     * 解析费用输入框的文本（纯函数）。
     *
     * 与 token 输入同样宽容（允许 `_`、半角/全角逗号、空格分组），但允许一个小数点；
     * 空串按 0 处理（= 不限）。
     *
     * @return 0.0 = 不限；null = 非法输入（负数、多个小数点、字母、超出上限）
     */
    fun parseCostInput(raw: String): Double? {
        val normalized = raw.filterNot { it == '_' || it == ',' || it == '，' || it.isWhitespace() }
        if (normalized.isEmpty()) return 0.0
        if (normalized.count { it == '.' } > 1) return null
        if (normalized.any { !it.isDigit() && it != '.' }) return null
        if (normalized == ".") return null
        val value = normalized.toDoubleOrNull() ?: return null
        return if (value < 0.0 || value > MAX_COST_INPUT_USD) null else value
    }

    /** 费用输入的上限：再大没有实际意义，也能挡住手滑多打几位。 */
    const val MAX_COST_INPUT_USD: Double = 10_000.0

    /**
     * 解析预算输入框的文本（纯函数，便于单测）。
     *
     * 规则与上下文窗口输入保持一致的宽容度：允许 `_` / 半角与全角逗号 / 空格分隔，
     * 但**只接受纯数字**；空串按 0 处理（= 不限，用户清空输入框就是想关掉上限）。
     *
     * @return 0 = 不限；null = 非法输入（负数、含字母、超出 [MAX_LIMIT_INPUT]）
     */
    fun parseLimitInput(raw: String): Long? {
        val normalized = raw.filterNot { it == '_' || it == ',' || it == '，' || it.isWhitespace() }
        if (normalized.isEmpty()) return 0L
        if (normalized.any { it < '0' || it > '9' }) return null
        val value = normalized.toLongOrNull() ?: return null
        if (value > MAX_LIMIT_INPUT) return null
        return value
    }
}
