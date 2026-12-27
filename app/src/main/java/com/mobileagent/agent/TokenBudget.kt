package com.mobileagent.agent

/**
 * token 估算与压缩阈值派生（纯逻辑，便于单测）。
 *
 * 定位：只决定「何时开始压缩」，**不参与**历史裁剪与装箱——字符预算仍是硬护栏。
 * 估算系数与 [RequestBudget.CHARS_PER_TOKEN] 保持同一口径：2.5 字符/token
 * （1.23.111 由 3.0 校准，依据真机 usage 三组反推实测 2.476～2.501）。
 */
object TokenBudget {

    /** 配置未填时的窗口（0 = 未配置，压缩阈值回落到既有字符常量，行为不变）。 */
    const val UNSET_WINDOW_TOKENS = 0

    /** 设置页可接受的窗口上限：挡住误输入的天文数字，实际阈值还会被历史字符预算钳制。 */
    const val MAX_WINDOW_TOKENS = 2_000_000

    /**
     * 「最大输出 tokens」可填范围（1.23.36 D）。
     *
     * 下限挡住 0/负数（会让输出预留失效），上限挡住误输入；真实取值还会被模型
     * max_output_tokens 与窗口比例双重钳制，这里只做输入合法性校验。
     */
    const val MIN_OUTPUT_TOKENS = 256
    const val MAX_OUTPUT_TOKENS = 1_000_000

    /** 触发压缩的窗口占用比：用到一半就先摘要，给摘要请求本身留出余量。 */
    private const val COMPRESS_WINDOW_RATIO = 0.5

    /** 估算口径：中日韩 2.5 字符 ≈ 1 token（1.23.111 由 3.0 校准，见 [RequestBudget.CHARS_PER_TOKEN]）。 */
    private const val CHARS_PER_TOKEN = 2.5

    /**
     * 粗略估算 token 数：中日韩 2.5 字符 1 token、ASCII 3.3 字符 1 token、其它 1.67 字符 1 token。
     *
     * 用整数累加（统一分母 20）避免浮点误差，结果向上取整；空串返回 0。
     * 该值只用于阈值派生与日志，不用于费用结算。
     *
     * 1.23.111 系数校准：权重由 4/3/6（分母 12，即 3/4/2 字符每 token）等比放大到
     * 8/6/12（分母 20，即 2.5/3.33/1.67），与 [RequestBudget.estimateInputTokensFromChars]
     * 的 2.5 字符/token 主口径对齐，避免「阈值派生」与「预检」两套系数互相打架。
     */
    fun estimateTokens(text: String): Int {
        if (text.isEmpty()) return 0
        var score = 0
        for (ch in text) {
            score += when {
                isCjk(ch) -> 8
                ch.code < 128 -> 6
                else -> 12
            }
        }
        return ceilDiv(score, 20)
    }

    /** 多条文本合计估算（用于「整段历史占多少 token」）。 */
    fun estimateTokens(texts: Iterable<String>): Int = texts.sumOf { estimateTokens(it) }

    /** 只有字符总量时的保守估算；用于附件文件大小等不可直接展开的预算项。 */
    fun estimateTokensFromCharCount(chars: Int): Int =
        if (chars <= 0) 0 else ceilDiv(chars * 2, 5)

    /**
     * 由上下文窗口派生压缩触发的**字符**阈值。
     *
     * - [windowTokens] <= 0（未配置）→ 返回 [fallbackChars]，与 1.21.30 完全一致；
     * - 派生值钳在 (保留区字符数, [maxHistoryChars]) 开区间内：
     *   低于保留区会导致「刚保留就被摘要」，不低于裁剪预算会导致裁剪先发生、压缩永不触发。
     */
    fun compressThresholdChars(
        windowTokens: Int,
        keepRecentChars: Int,
        maxHistoryChars: Int,
        fallbackChars: Int = ContextCompressor.DEFAULT_THRESHOLD_CHARS
    ): Int {
        if (windowTokens <= 0) return fallbackChars
        val upper = maxHistoryChars - 1
        if (upper < 1) return fallbackChars
        val lower = keepRecentChars + 1
        if (lower > upper) return fallbackChars.coerceIn(1, upper)
        val derived = (windowTokens * COMPRESS_WINDOW_RATIO * CHARS_PER_TOKEN).toInt()
        return derived.coerceIn(lower, upper)
    }

    /** 与 [compressThresholdChars] 配套的 token 阈值；未配置窗口时返回 0（= 不看 token）。 */
    fun compressThresholdTokens(windowTokens: Int): Int {
        if (windowTokens <= 0) return 0
        val derived = (windowTokens * COMPRESS_WINDOW_RATIO).toInt()
        return if (derived > 0) derived else 0
    }

    /**
     * 解析设置页「上下文窗口」输入框：空白 → [UNSET_WINDOW_TOKENS]（= 自动，落回 40_000 字符阈值）。
     *
     * 容忍从文档里抄来的分隔符（`128_000`、`128,000`、`128 000`），其余字符一律视为非法；
     * 非法或超过 [MAX_WINDOW_TOKENS] 返回 null，由界面提示错误、不写盘。
     */
    fun parseWindowTokensInput(raw: String): Int? {
        val normalized = raw.filterNot { it == '_' || it == ',' || it == '，' || it.isWhitespace() }
        if (normalized.isEmpty()) return UNSET_WINDOW_TOKENS
        if (normalized.any { it < '0' || it > '9' }) return null
        val value = normalized.toLongOrNull() ?: return null
        if (value > MAX_WINDOW_TOKENS) return null
        return value.toInt()
    }

    private fun isCjk(ch: Char): Boolean {
        val c = ch.code
        return c in 0x3400..0x4DBF || c in 0x4E00..0x9FFF ||
            c in 0xF900..0xFAFF || c in 0x3040..0x30FF || c in 0xAC00..0xD7AF
    }

    private fun ceilDiv(value: Int, divisor: Int): Int = (value + divisor - 1) / divisor
}
