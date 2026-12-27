package com.mobileagent.ui.chat

import com.mobileagent.agent.sidecar.SidecarPrompts
import com.mobileagent.agent.sidecar.isFallbackTitlePunctuation

/** 为自动会话命名准备的受限提示词：只依据首轮问答，不带工具日志或隐式上下文。 */
internal fun buildSessionTitlePrompt(userText: String, assistantText: String): String =
    SidecarPrompts.Default.title(userText, assistantText)

// ---------------------------------------------------------------------------
// 清洗与收敛的实现已迁到 com.mobileagent.agent.sidecar.TitleClean（旁路组件要用，
// 依赖方向只能是 ui → agent，不能反过来）。这里保留同名转发壳：既有单测直接调
// cleanGeneratedSessionTitle / ellipsizeTitle，签名与行为一字不变。
// ---------------------------------------------------------------------------

/** 去掉模型常见的“标题：”、引号和多行解释，只保留一行可见标题。 */
internal fun cleanGeneratedSessionTitle(raw: String): String? =
    com.mobileagent.agent.sidecar.cleanGeneratedSessionTitle(raw)

/** 把标题收敛到 [max] 个字符（UTF-16 code unit）以内；实现见 sidecar 版同名函数。 */
internal fun ellipsizeTitle(raw: String, max: Int = GENERATED_TITLE_MAX_CHARS): String =
    com.mobileagent.agent.sidecar.ellipsizeTitle(raw, max)

// ---------------------------------------------------------------------------
// 本地兜底标题：模型不可用 / 调用失败时，直接从首条用户消息里抽一句人话。
// ---------------------------------------------------------------------------

/**
 * 生成标题（模型输出清洗与本地兜底共用）的统一字符上限，按字符（UTF-16 code unit）计。
 *
 * 唯一来源已迁到 sidecar 包的 `TitleClean.kt`（实现搬过去后仍需同一个数）；
 * 这里只做同口径别名，避免两份常量各自漂移。
 */
internal const val GENERATED_TITLE_MAX_CHARS = com.mobileagent.agent.sidecar.GENERATED_TITLE_MAX_CHARS

/** 本地兜底标题路径的字符上限，与 [GENERATED_TITLE_MAX_CHARS] 同一口径（32）。 */
private const val FALLBACK_TITLE_MAX_CHARS = GENERATED_TITLE_MAX_CHARS

/** 判定一行“有实质内容”所需的最少「非数字字母/汉字」字符数。 */
private const val FALLBACK_TITLE_MIN_MEANINGFUL_CHARS = 4

/** Markdown 结构行前缀：标题、引用、列表符号。 */
private const val FALLBACK_TITLE_STRUCTURE_PREFIXES = "#>-*+"

/** 行首编号/步骤标记：剥掉后若仍有内容，则该行仍可作为标题候选。 */
private val FALLBACK_TITLE_LINE_MARKER = Regex(
    "^(?:步骤\\s*\\d+|第\\d+[步章节]|\\d+[.、)、）]|\\d{1,2}(?=\\s)|[①-⑳]|[a-zA-Z][.)](?=\\s))\\s*"
)

/** 纯日期/时间行，如 2024-05-01、2024/5/1、2024年5月、12:30、5月1日。 */
private val FALLBACK_TITLE_DATE_TIME_LINE = Regex(
    "^(?:\\d{4}[-/年]\\d{1,2}|\\d{1,2}[:：]\\d{2}|\\d{1,2}月\\d{1,2}日)"
)

/**
 * 从首条用户消息里抽一个兜底会话标题；抽不出人话时返回 null（由调用方决定是否保留默认标题）。
 *
 * 跳过：空行、``` 围栏（含围栏内全部内容）、Markdown 结构行、纯日期/时间行；
 * 取第一行「非数字且非标点字符数 ≥ 4」的文本，清理行内标记后收敛到 [FALLBACK_TITLE_MAX_CHARS]（=32）以内。
 */
internal fun fallbackSessionTitle(userText: String): String? {
    var insideFence = false
    for (rawLine in userText.lineSequence()) {
        val line = rawLine.trim()
        if (line.isEmpty()) continue
        if (line.startsWith("```")) {
            insideFence = !insideFence
            continue
        }
        if (insideFence) continue
        if (line[0] in FALLBACK_TITLE_STRUCTURE_PREFIXES) continue
        if (FALLBACK_TITLE_DATE_TIME_LINE.containsMatchIn(line)) continue
        val withoutMarker = stripFallbackTitleLineMarker(line)
        if (withoutMarker.isEmpty()) continue
        if (countFallbackTitleMeaningfulChars(withoutMarker) < FALLBACK_TITLE_MIN_MEANINGFUL_CHARS) continue
        return finishFallbackTitle(cleanFallbackTitleInline(withoutMarker))
    }
    return null
}

/** 反复剥掉行首编号/步骤标记，直到不再变化。 */
private fun stripFallbackTitleLineMarker(line: String): String {
    var current = line.trim()
    while (current.isNotEmpty()) {
        val next = current.replaceFirst(FALLBACK_TITLE_LINE_MARKER, "").trim()
        if (next == current) break
        current = next
    }
    return current
}

/** 统计「非数字且非标点」的字符数，汉字与拉丁字母都算有效内容。 */
private fun countFallbackTitleMeaningfulChars(text: String): Int =
    text.count { !it.isDigit() && it.isLetter() }

/** 清掉行内残留的 Markdown 标记、归一空白、剪掉首尾标点。 */
private fun cleanFallbackTitleInline(text: String): String = text
    .replace("**", "")
    .replace("~~", "")
    .replace("`", "")
    .replace(Regex("\\s+"), " ")
    .trim { it.isWhitespace() || isFallbackTitlePunctuation(it) }

/**
 * 收敛到 [FALLBACK_TITLE_MAX_CHARS] 以内：断句/硬截断规则统一交给 [ellipsizeTitle]，
 * 这里只补兜底路径自己的收尾（去掉行尾残留标点、过滤无意义结果）。
 */
private fun finishFallbackTitle(cleaned: String): String? {
    val title = ellipsizeTitle(cleaned, FALLBACK_TITLE_MAX_CHARS)
        .trim { it.isWhitespace() || (isFallbackTitlePunctuation(it) && it != '…') }
    if (title.length < 2) return null
    if (title.none { it.isLetter() }) return null
    return title
}