package com.mobileagent.voice

/** 把 Markdown 回复整理成适合朗读的纯文本：去代码块与标记，压空行，限长。 */
fun speechText(markdown: String, maxChars: Int = 3000): String {
    val withoutFences = stripCodeFencesLinear(markdown)
    val plain = withoutFences
        .replace(Regex("`([^`]*)`"), "$1")
        .replace(Regex("!\\[([^\\]]*)\\]\\([^)]*\\)"), "$1")
        .replace(Regex("\\[([^\\]]*)\\]\\([^)]*\\)"), "$1")
        .lineSequence()
        .joinToString("\n") { it.trimStart('#', '>', '-', '*', ' ').trimEnd() }
        .replace("**", "")
        .replace("__", "")
        .replace(Regex("\n{3,}"), "\n\n")
        .trim()

    return plain.take(maxChars)
}

/** 语音识别结果拼进输入框：已有内容时用空格分隔。 */
fun appendVoiceText(current: String, addition: String): String {
    val text = addition.trim()
    if (text.isEmpty()) return current
    return if (current.isBlank()) text else "${current.trimEnd()} $text"
}

/** 线性扫描替换闭合代码块，避免未闭合 ``` 引发正则二次回溯。 */
private fun stripCodeFencesLinear(text: String): String {
    if (!text.contains("```")) return text
    val out = StringBuilder(text.length)
    var pos = 0
    while (pos < text.length) {
        val open = text.indexOf("```", pos)
        if (open < 0) {
            out.append(text, pos, text.length)
            break
        }
        val close = text.indexOf("```", open + 3)
        if (close < 0) {
            out.append(text, pos, text.length)
            break
        }
        out.append(text, pos, open)
        out.append("（代码略）")
        pos = close + 3
    }
    return out.toString()
}
