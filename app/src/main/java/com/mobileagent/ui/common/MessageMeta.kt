package com.mobileagent.ui.common

import com.mobileagent.data.stats.TokenStats
import java.util.Locale

/**
 * 助手消息下方的元信息行：`↑输入 ↓输出 ⚡速度 ⏱耗时`。
 * 供应商没回 usage 时只显示耗时段；全都没有时返回 null（不显示空行）。
 *
 * @param cachedLabel 「缓存」这类已本地化的词；为 null 或 blank 时不展示缓存段。
 *   缓存 token 已含在 [promptTokens] 内，只作提示，不重复计入总量。
 */
fun messageMetaLine(
    promptTokens: Int?,
    completionTokens: Int?,
    durationMs: Long?,
    firstTokenMs: Long?,
    cachedTokens: Int? = null,
    cachedLabel: String? = null,
    memoryLabel: String? = null
): String? {
    val parts = mutableListOf<String>()
    if (promptTokens != null || completionTokens != null) {
        parts += promptSegment(promptTokens ?: 0, cachedTokens, cachedLabel) +
            " ↓${compactTokenCount(completionTokens ?: 0)} tokens"
    }
    generationSpeed(completionTokens, durationMs, firstTokenMs)?.let {
        parts += String.format(Locale.US, "⚡%.1f tok/s", it)
    }
    if (durationMs != null) {
        parts += String.format(Locale.US, "⏱%.1fs", durationMs / 1000.0)
    }
    memoryLabel?.takeIf { it.isNotBlank() }?.let { parts += it }
    return parts.takeIf { it.isNotEmpty() }?.joinToString("  ")
}

/** 输入段：`↑2.6k tokens`，有缓存时补一个 `（缓存 2.3k）`。 */
private fun promptSegment(promptTokens: Int, cachedTokens: Int?, cachedLabel: String?): String {
    val head = "↑${compactTokenCount(promptTokens)} tokens"
    val cached = cachedTokens?.takeIf { it > 0 }
    val label = cachedLabel?.takeIf { it.isNotBlank() }
    if (cached == null || label == null) return head
    return "$head（$label ${compactTokenCount(cached)}）"
}

/** 大数压缩成 1.0k / 12.3k / 690.1M，与统计页保持同一套阈值。 */
fun compactTokenCount(value: Int): String = TokenStats.formatTokens(value.toLong())

/** 生成速度（tok/s）：分母用「结束 − 首字」，首字未知时退回总耗时。 */
fun generationSpeed(completionTokens: Int?, durationMs: Long?, firstTokenMs: Long?): Float? {
    val tokens = completionTokens?.takeIf { it > 0 } ?: return null
    val duration = durationMs?.takeIf { it > 0 } ?: return null
    val generateMs = (duration - (firstTokenMs ?: 0)).takeIf { it > 0 } ?: return null
    return tokens / (generateMs / 1000f)
}

/**
 * 思考耗时的数值文本（「思考了 %s 秒」的模板与翻译交给界面，如 `stringResource(R.string.msg_reasoning, ...)`）。
 * ≥10 秒取整，否则保留一位小数。
 *
 * 返回 null 表示没有可信的耗时：`reasoningMs` 为空，或小到会被格式化成 `0.0`
 * （< 100ms）。此时界面应改显示不带秒数的 [R.string.msg_reasoning_brief]，
 * 而不是「思考了 0.0 秒」这种明显的假数据。
 */
fun reasoningSecondsText(reasoningMs: Long?): String? {
    val ms = reasoningMs ?: return null
    if (ms < MIN_REASONING_MS) return null
    val seconds = ms / 1000.0
    return if (seconds >= 10) {
        seconds.toInt().toString()
    } else {
        String.format(Locale.US, "%.1f", seconds)
    }
}

/** 低于这个值的思考耗时会被四舍五入成 `0.0`，视为无效。 */
private const val MIN_REASONING_MS = 100L
