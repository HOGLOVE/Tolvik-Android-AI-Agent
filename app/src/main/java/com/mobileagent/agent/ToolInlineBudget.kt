package com.mobileagent.agent

/**
 * 单条工具结果的内联额度推导（1.23.33，任务书 3.6）。
 *
 * 口径：
 * - 以模型上下文窗口（token）为基准，而不是写死某个字符数；
 *   窗口来自 [resolveRequestChainContextBudget]（主/备模型取最严，未知窗口保守回落）。
 * - token→字符换算沿用 [RequestBudget.CHARS_PER_TOKEN] 的同一口径（2.5 字符/token，
 *   1.23.111 由 3 字符校准而来），避免「工具截断」与「预检」两套系数互相打架。
 * - 单条结果最多占窗口的 1/[INLINE_WINDOW_SHARE]，防止一条大输出吃光历史预算。
 * - 额度只降不升：永远不超过工具自声明的 [ToolOutputPolicy] 上限，
 *   因此常规窗口下小结果行为与旧版字节级一致。
 * - 预算极度紧张时降到 [MIN_INLINE_CHARS] 地板，由 envelope 降级为 SUMMARY，
 *   而不是静默丢弃结果。
 *
 * 纯函数；只依赖稳定输入（策略、窗口、是否出错），保证同一条消息在
 * 本轮生成与后续回灌重建时渲染结果一致（前缀缓存确定性，1.23.9 教训）。
 */
internal object ToolInlineBudget {

    /** 单条结果占上下文窗口的最大份额（1/8）。 */
    const val INLINE_WINDOW_SHARE = 8

    /** 内联额度地板（字符）：低于此值 envelope 降级为仅摘要。 */
    const val MIN_INLINE_CHARS = 500

    /** 出错结果的内联地板：错因必须留得下，高于普通地板。 */
    const val MIN_ERROR_INLINE_CHARS = 2_000

    /**
     * 与 [RequestBudget.CHARS_PER_TOKEN] 同一口径：2.5 字符 ≈ 1 token。
     * 用整数分数（5/2）表达，避免浮点在额度边界上产生 1 token 的抖动。
     */
    private const val CHARS_PER_TOKEN_NUM = 5L
    private const val CHARS_PER_TOKEN_DEN = 2L

    /**
     * @param windowTokens 模型上下文窗口（token）；<=0 表示未知，
     *                     回落到工具自声明上限（保守，不额外收紧）。
     */
    fun inlineCapChars(policy: ToolOutputPolicy, isError: Boolean, windowTokens: Int): Int =
        inlineCapChars(policy, isError, windowTokens, null)

    /**
     * 1.23.33 融合修订版（任务书 Batch 2.1–2.8）：在窗口份额之上再受**剩余预算**约束。
     *
     * - 窗口份额只决定「单条最多占窗口的 1/8」，不代表上下文里真有这么多空位；
     * - [remaining] 为 null 表示预算未知（纯函数调用/旧口径），行为与初版一致；
     * - 预算耗尽（remaining<=0）时返回 0，由 envelope 降级为 SUMMARY，
     *   **绝不**因为「结果比窗口份额小」就判定可以完整交付；
     * - 错误结果的最小地板同样被剩余量钳制，不突破总预算。
     */
    fun inlineCapChars(
        policy: ToolOutputPolicy,
        isError: Boolean,
        windowTokens: Int,
        remaining: ToolOutputBudget?
    ): Int {
        val base = if (isError) policy.errorMaxChars else policy.deliveryMaxInlineChars
        val windowCap = if (windowTokens <= 0) {
            base
        } else {
            val windowChars = windowTokens.toLong() * CHARS_PER_TOKEN_NUM / CHARS_PER_TOKEN_DEN
            val shareCap = (windowChars / INLINE_WINDOW_SHARE).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val floor = if (isError) minOf(base, MIN_ERROR_INLINE_CHARS) else minOf(base, MIN_INLINE_CHARS)
            base.coerceAtMost(maxOf(shareCap, floor))
        }
        if (remaining == null) return windowCap
        val available = minOf(
            remaining.remainingChars.coerceAtLeast(0),
            remaining.remainingTokens.coerceAtLeast(0).toLong()
                .times(CHARS_PER_TOKEN_NUM)
                .div(CHARS_PER_TOKEN_DEN)
                .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        )
        return windowCap.coerceAtMost(available)
    }
}
