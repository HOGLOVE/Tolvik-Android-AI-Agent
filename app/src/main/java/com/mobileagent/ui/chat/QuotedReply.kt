package com.mobileagent.ui.chat

/**
 * 引用回复的纯函数集合。
 *
 * 设计约束：
 * - 不落库、不改网络层：引用只在本轮请求里作为**文本前缀**注入，因此必须是纯字符串变换，
 *   便于单测覆盖截断/空串/多行等边界（否则只能等真机点一遍才敢信）。
 * - 截断按字符数而非字节数：中文一条占的宽度大，按 80 字截断在窄屏上仍可能超一行，
 *   所以由 UI 层再用 maxLines 兜住，这里只保证「不把整条原文灌进上下文」。
 */

/** 引用条/请求前缀里展示的最大摘要长度。 */
const val QUOTED_SUMMARY_MAX_CHARS: Int = 80

/** 单行摘要：压掉换行与连续空白，避免把多行原文摊成一行长文。 */
fun normalizeQuotedSummary(raw: String, maxChars: Int = QUOTED_SUMMARY_MAX_CHARS): String {
    val collapsed = raw
        .replace('\r', ' ')
        .replace('\n', ' ')
        .replace(Regex("[ \\t]+"), " ")
        .trim()
    if (collapsed.length <= maxChars) return collapsed
    // 从 maxChars-1 处截断再补省略号，保证结果不超过 maxChars
    return collapsed.take(maxChars - 1).trimEnd() + "…"
}

/**
 * 生成请求体内容头部的引用前缀；无引用时返回 null（调用方应保持原样，不加空行）。
 *
 * 形如：
 * ```
 * [引用 #42 · 你] 帮我看下这段报错……
 *
 * ```
 * 结尾带空行，让后续正文与引用之间有视觉分隔，模型也更容易分辨指令边界。
 */
fun buildQuotedPrefix(quotedId: Long?, quotedRole: String?, quotedSummary: String?): String? {
    if (quotedId == null || quotedId <= 0) return null
    val role = quotedRole?.takeIf { it.isNotBlank() } ?: "?"
    val summary = normalizeQuotedSummary(quotedSummary.orEmpty())
    if (summary.isEmpty()) return null
    return "[引用 #$quotedId · $role] $summary\n\n"
}

/** 把引用前缀拼到正文前；无前缀时原样返回。 */
fun prependQuotedPrefix(text: String, prefix: String?): String =
    if (prefix.isNullOrEmpty()) text else prefix + text
