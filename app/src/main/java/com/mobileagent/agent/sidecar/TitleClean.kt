package com.mobileagent.agent.sidecar

/**
 * 自动会话标题的清洗与收敛（从 `com.mobileagent.ui.chat.SessionTitleGenerator` 迁来）。
 *
 * 为什么搬到这里：旁路组件 [TitleSidecar] 需要清洗模型输出，但它属于 `agent` 层，
 * 不能反过来 import `ui.chat`（依赖方向必须是 ui → agent）。函数实现搬进本包后，
 * 原文件保留同名 `internal` 转发壳，既有单测的调用点与签名一字不变。
 *
 * 全部是纯字符串函数：不引用 Android 类型，可直接 JVM 单测。
 */

/**
 * 生成标题（模型输出清洗与本地兜底共用）的统一字符上限，按字符（UTF-16 code unit）计。
 *
 * 与标题提示词里「中文不超过 32 个汉字」的提示口径一致：清洗与兜底都不再各自
 * 手写超限值，避免两处上限漂移。口径调整：上限由 20 放宽到 32，断句区间仍从 12 起（12..32）。
 */
internal const val GENERATED_TITLE_MAX_CHARS = 32

/** 允许作为断句点标点的最小下标，保证断句后标题不至于太短。 */
private const val FALLBACK_TITLE_MIN_BREAK_INDEX = 12

/** 12..32 区间内可用于断句的标点，以及首尾需要剪掉的标点。 */
private const val FALLBACK_TITLE_PUNCTUATION =
    "，。！？；：、,.!?;:|/\\（）()【】[]「」『』《》<>“”‘’\"'`~—–-…"

/** 该字符是否属于可断句的标点集合。 */
internal fun isFallbackTitlePunctuation(ch: Char): Boolean = ch in FALLBACK_TITLE_PUNCTUATION

/** 去掉模型常见的“标题：”、引号和多行解释，只保留一行可见标题。 */
private val TITLE_PREFIX_REGEX = Regex("^(?:会话标题|标题|title)\\s*[:：-]\\s*", RegexOption.IGNORE_CASE)
private val TITLE_MULTI_SPACE_REGEX = Regex("\\s+")

internal fun cleanGeneratedSessionTitle(raw: String): String? {
    val firstLine = raw.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
    if (firstLine.isBlank()) return null
    val withoutPrefix = firstLine.replaceFirst(TITLE_PREFIX_REGEX, "")
    val cleaned = withoutPrefix
        .trim()
        .trim('"', '\'', '“', '”', '‘', '’', '`', '*', '#', '：', ':', ' ')
        .replace(TITLE_MULTI_SPACE_REGEX, " ")
        .trim()
    if (cleaned.length < 2) return null
    return ellipsizeTitle(cleaned)
}

/**
 * 把标题收敛到 [max] 个字符（UTF-16 code unit）以内。
 *
 * - trim 后不超长：原样返回；
 * - 超长：在 [FALLBACK_TITLE_MIN_BREAK_INDEX]..[max] 区间（12..32）找最后一个标点，找到就保留到该标点（含标点、不加省略号），
 *   让标题停在整句上；
 * - 区间内没有标点：在 [max] 处硬截断并追加全角省略号「…」，避免把半句话写进数据库。
 */
internal fun ellipsizeTitle(raw: String, max: Int = GENERATED_TITLE_MAX_CHARS): String {
    val text = raw.trim()
    if (text.length <= max) return text
    var keep = max
    while (keep >= FALLBACK_TITLE_MIN_BREAK_INDEX) {
        if (isFallbackTitlePunctuation(text[keep - 1])) return text.substring(0, keep)
        keep--
    }
    var cut = max
    if (cut > 0 && cut < text.length && Character.isLowSurrogate(text[cut])) cut -= 1
    return text.substring(0, cut) + "…"
}