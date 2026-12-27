package com.mobileagent.ui.chat

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import com.mobileagent.model.AppearanceLimits
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 超长文本自动转文档附件的纯逻辑判定与命名规则（与 Android 解耦，便于单测）。
 */
internal object LongTextDocumentConverter {
    private val FILE_STAMP_FMT: java.time.format.DateTimeFormatter =
        java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS", Locale.US)


    private val MARKDOWN_HEADING_REGEX = Regex("(?m)^#{1,6}\\s+\\S")
    private val AUTO_CONVERTED_NAME_REGEX = Regex("^(?:长文本|long_text)_\\d{8}_\\d{6}(?:_\\d{3})?\\.(?:md|txt)$")
    const val DEFAULT_FILE_PREFIX = "长文本"

    /** 正文达到或超过用户设定的字符阈值时触发转换。 */
    fun shouldConvert(text: String, threshold: Int): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        return trimmed.length >= AppearanceLimits.clampLongTextToDocThreshold(threshold)
    }

    /** 含明显 Markdown 标题或代码块特征时存为 .md，否则存为 .txt。 */
    fun suggestExtension(text: String): String =
        if (text.contains("```") || MARKDOWN_HEADING_REGEX.containsMatchIn(text)) "md" else "txt"

    /** 生成带毫秒时间戳的可读文档名，例如 `长文本_20261224_224015_123.md` / `long_text_...md`。 */
    fun buildFileName(
        text: String,
        timestampMs: Long = System.currentTimeMillis(),
        prefix: String = DEFAULT_FILE_PREFIX
    ): String {
        val safePrefix = prefix.trim().ifEmpty { DEFAULT_FILE_PREFIX }
        val stamp = java.time.Instant.ofEpochMilli(timestampMs).atZone(java.time.ZoneId.systemDefault()).format(FILE_STAMP_FMT)
        val ext = suggestExtension(text)
        return "${safePrefix}_$stamp.$ext"
    }

    /** 判断附件名是否由超长文本自动转换生成，用于编辑重发时去重替换。 */
    fun isAutoConvertedName(name: String): Boolean = AUTO_CONVERTED_NAME_REGEX.matches(name.trim())

    /** 若存在引用前缀（text != typedText），仅替换用户正文部分，保留引用上下文。 */
    fun replaceBodyKeepingPrefix(fullText: String, typedText: String, replacement: String): String {
        if (fullText == typedText) return replacement
        val idx = fullText.lastIndexOf(typedText)
        return if (idx >= 0) {
            fullText.substring(0, idx) + replacement + fullText.substring(idx + typedText.length)
        } else {
            replacement
        }
    }
}
