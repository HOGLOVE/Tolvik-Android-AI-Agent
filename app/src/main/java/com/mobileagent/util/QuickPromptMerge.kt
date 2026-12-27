package com.mobileagent.util

/**
 * 把一条快捷提示词并入输入框现有文本（UX Batch 2.3）。
 *
 * 规则：
 *  - 输入框为空 → 直接用提示词
 *  - 已有内容且以空白结尾 → 直接拼接
 *  - 其它 → 补一个空格后再拼，避免首尾粘成一个词
 *
 * 只负责「怎么拼」这一件事；光标位置由调用方（Compose 的 TextField）自行处理。
 */
fun mergePromptIntoInput(current: String, body: String): String {
    if (body.isBlank()) return current
    return when {
        current.isBlank() -> body
        current.endsWith(" ") || current.endsWith("\n") -> current + body
        else -> "$current $body"
    }
}
