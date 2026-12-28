package com.mobileagent.net

import kotlinx.serialization.json.booleanOrNull

/**
 * 按模型族收敛请求参数（纯函数，便于单测）。
 *
 * 背景（1.20.2，真机日志实证）：Kimi K3 对 `temperature` 只接受 1
 * （`invalid temperature: only 1 is allowed for this model`），对 `reasoning_effort`
 * 只接受 low / high / max（官方文档），而 Tolvik 会发 0.7 和 medium —— 一律 400。
 * 这类「推理模型锁参」在 o 系等模型上也是常态，因此按模型族匹配，而不是写死单模型。
 *
 * 1.21.7 收紧匹配：旧实现是裸 `contains("kimi-k3")`，两个方向都错——
 * 自建代理名 `my-kimi-k3-proxy` 会被误判成锁参（静默降低效果），
 * 而 `kimi/k3` 这类带别的分隔符的写法又会漏判。现改为 token 序列前缀匹配。
 */
private val LOCKED_TEMPERATURE_FAMILIES = listOf(listOf("kimi", "k3"))

/**
 * DeepSeek Flash 家族判定（1.23.32 修）。
 *
 * 官方模型 id 中段可能带版本号（deepseek-flash、deepseek-v4.1-flash……），
 * 旧的相邻 token 前缀匹配 [deepseek, flash] 会被版本段隔开而漏判——
 * 真机上的 deepseek-v4.1-flash 因此从未吃到族规则（OFF 不发显式 none、
 * MEDIUM 不就近升 high、MAX 被通用规则压成 high）。
 * 改为首 token=deepseek 且末 token=flash；首段不是 deepseek 的代理名（如
 * my-deepseek-flash-proxy）仍被排除。
 */
private fun isDeepSeekFlashFamily(model: String): Boolean {
    val tokens = modelTokens(model)
    if (tokens.firstOrNull() != "deepseek") return false
    val flashIdx = tokens.indexOf("flash")
    if (flashIdx < 1) return false
    val trailing = tokens.subList(flashIdx + 1, tokens.size)
    return trailing.all { t ->
        t.all(Char::isDigit) || t == "preview" || t == "latest" || t == "exp" || t == "beta"
    }
}

/**
 * 拆分模型名为 token 序列：Kimi-K3 → [kimi, k3]，kimi/k3 → [kimi, k3]。
 * 只按结构分隔符切，不切字母数字内部，因此 `gpt-4o` 仍是 [gpt, 4o]。
 *
 * 1.21.16：'.' 也算结构分隔符。带小版本号的写法（`kimi-k3.1-pro`）若只按 '-' 切会得到
 * [kimi, k3.1, pro]，与族 [kimi, k3] 前缀不等而**漏判**——本意是省略 temperature，
 * 结果照发 0.7，服务端直接 400。切掉 '.' 后得到 [kimi, k3, 1, pro]，前缀命中。
 */
private fun modelTokens(model: String): List<String> =
    model.lowercase()
        .split('-', '/', ':', '_', ' ', '.')
        .filter { it.isNotBlank() }

/**
 * 模型是否属于某个锁参族：要求 token 序列**以该族开头**。
 * 前缀语义（而非子序列）是关键 —— `kimi-k3-preview` 命中，`my-kimi-k3-proxy` 不命中。
 */
private fun matchesFamily(model: String, family: List<String>): Boolean {
    val tokens = modelTokens(model)
    return tokens.size >= family.size && tokens.subList(0, family.size) == family
}

private fun isLockedFamily(model: String): Boolean =
    LOCKED_TEMPERATURE_FAMILIES.any { matchesFamily(model, it) }

/** 该模型是否接受自定义 temperature；false = 请求里直接省略该字段（服务端用自己的默认值）。 */
internal fun supportsTemperature(model: String): Boolean = !isLockedFamily(model)

/**
 * 该模型的 reasoning_effort 取值。
 * kimi-k3 只认 low / high / max：medium 就近映射为 high（比 max 省 token，比 low 更接近原意）；
 * DeepSeek Flash 的 none 显式关闭思考；其他模型不发送 none，保持既有兼容行为。
 */
internal fun reasoningEffortFor(model: String, level: String?): String? {
    val deepSeekFlash = isDeepSeekFlashFamily(model)
    if (level == null) return null
    if (level.equals("none", ignoreCase = true)) return if (deepSeekFlash) "none" else null
    if (level.equals("max", ignoreCase = true) && !deepSeekFlash && !isLockedFamily(model)) return "high"
    return if ((isLockedFamily(model) || deepSeekFlash) && level.equals("medium", ignoreCase = true)) "high" else level
}

/**
 * Whether this endpoint/model pair requires reasoning_content to be replayed when tools are sent.
 * Automatic only for the official DeepSeek API host; compatible proxies remain user-configurable.
 */
internal fun requiresReasoningReplay(
    baseUrl: String,
    model: String,
    capabilities: ModelCapabilities? = null
): Boolean {
    val declared = capabilities?.apiCapabilities
        ?.get("chat_completions")
        ?.let { it as? kotlinx.serialization.json.JsonObject }
        ?.get("reasoning_content_replay")
        ?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.booleanOrNull }
    if (declared != null) return declared
    if (!isDeepSeekFlashFamily(model)) return false
    val host = runCatching { java.net.URI(baseUrl).host?.lowercase() }.getOrNull() ?: return false
    return host == "api.deepseek.com" || host.endsWith(".api.deepseek.com")
}

/**
 * 反应式降级判定（1.21.7）：网络层抛出的错误信息是否表示「服务端拒绝 temperature /
 * reasoning_effort」。命中则本次请求去掉这两个字段重发一次，不再靠事前白名单猜。
 *
 * 只认 HTTP 400：其他状态码（401 / 429 / 5xx）与这两个参数无关，不能误触发降级。
 */
private val HTTP_400_PATTERN = Regex("""(^|\D)400(\D|$)""")

private val PARAM_REJECTION_KEYWORDS = listOf("temperature", "reasoning_effort", "reasoning effort")

internal fun shouldStripParams(errorMessage: String?): Boolean {
    if (errorMessage.isNullOrBlank()) return false
    if (!HTTP_400_PATTERN.containsMatchIn(errorMessage)) return false
    val lower = errorMessage.lowercase()
    return PARAM_REJECTION_KEYWORDS.any { lower.contains(it) }
}
