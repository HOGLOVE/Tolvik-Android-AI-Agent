package com.mobileagent.net

/**
 * 按模型名猜测上下文窗口的启发式兜底表。
 *
 * 定位：这是 `resolveContextWindow` 的最后一级兜底——只有在手动覆盖为空、且 /models
 * 也没有声明 `context_window` 的「完全未知」场景才会被问到。因此本表刻意保守：
 * 只收录「厂商公开文档里稳定成立」的量级（Gemini 1M、Claude 200K、主流开源与
 * OpenAI 128K），其余一律返回 0，交给上层 ContextBudgetManager 套保守预算，
 * 绝不为了「看起来更聪明」而抬高预算。
 *
 * 纯函数、无 Android 依赖、无可变状态，可在 JVM 单测里直接调用。
 */
internal object HeuristicContextWindows {

    /**
     * 有序规则表：**先匹配先返回**，所以顺序即优先级。
     *
     * 排序原则：先厂商/家族关键词（越具体越靠前），泛化的 `1m` 标记放最后。这样
     * 名字里带 1M 字样的 `claude-*-1m`、`deepseek-*-1m` 变体仍按 200K/128K 处理——
     * 下调预算可以忍，凭一个模糊标记把预算抬到 1M 不行。
     */
    private val rules: List<Pair<String, Int>> = listOf(
        // 单家厂商的稳定量级
        "gemini" to 1_000_000,
        "claude" to 200_000,
        "deepseek" to 128_000,
        // OpenAI 家族（这几代在 /models 里通常不声明 context_window，同为 128K 档）
        "gpt-4.1" to 128_000,
        "gpt-4o" to 128_000,
        "o1" to 128_000,
        "o3" to 128_000,
        "o4" to 128_000,
        // 国内厂商的常见 128K 档位
        "qwen" to 128_000,
        "glm" to 128_000,
        "kimi" to 128_000,
        "moonshot" to 128_000,
        "yi" to 128_000,
        "ernie" to 128_000,
        "hunyuan" to 128_000,
        "doubao" to 128_000,
        "step" to 128_000,
        "minimax" to 128_000,
        "baichuan" to 128_000,
        // 名字里自带 1M 标记的变体（如 xxx-1m、xxx-1m-preview、1_000_000 字面量）
        "1_000_000" to 1_000_000,
        "-1m-" to 1_000_000,
        "1m" to 1_000_000
    )

    /**
     * 名字里显式写了窗口量级（如 `-8k`、`-32k`、`-128k`）时，按字面值精确取值。
     *
     * 这一级排在厂商关键词之前：否则 `moonshot-v1-8k` 先命中 `moonshot` 会被判成 128K，
     * 等于把 8K 模型的上限抬高 16 倍，正好违反「宁可返回 0 也不抬高预算」的原则。
     * k 按 1000 折算（8k → 8_000），比 8192 的行业口径略小，方向上仍是保守的。
     */
    private val explicitWindow = Regex("""(?<![0-9])(\d{1,4})k(?![a-z0-9])""")

    /**
     * 返回模型名对应的启发式上下文窗口（token 数）；无法高置信度判断时返回 0（未知）。
     *
     * 匹配方式是「模型名转小写后包含关键词」，不做复杂语义推断，也不看 baseUrl 与厂商——
     * 网关常把模型改名（如 `deepseek-v4.1-flash-1017`），名字里的厂商标识才可靠。
     */
    fun of(model: String): Int {
        val id = model.trim().lowercase()
        if (id.isEmpty()) return 0
        explicitWindow.find(id)?.let { match ->
            val tokens = match.groupValues[1].toIntOrNull()?.times(1000) ?: 0
            if (tokens > 0) return tokens
        }
        for ((keyword, tokens) in rules) {
            if (id.contains(keyword)) return tokens
        }
        return 0
    }
}