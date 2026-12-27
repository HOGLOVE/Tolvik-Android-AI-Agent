package com.mobileagent.ui.common

private val HTML_TAG_REGEX = Regex("<(html|body|div|p|span|table|h[1-6]|ul|ol|li)\\b", RegexOption.IGNORE_CASE)

/** 把一条消息渲染成 WebView 可加载的 HTML。纯逻辑，便于单测。 */
fun messageHtml(content: String): String {
    val looksLikeHtml = HTML_TAG_REGEX.containsMatchIn(content)
    val body = if (looksLikeHtml) content else "<pre>${escapeHtml(content)}</pre>"
    return """
        <!DOCTYPE html>
        <html><head>
        <meta name="viewport" content="width=device-width, initial-scale=1">
        <style>
        body { margin: 12px; font-family: sans-serif; line-height: 1.6; word-wrap: break-word; }
        pre { white-space: pre-wrap; word-wrap: break-word; font-size: 13px; }
        img, table { max-width: 100%; }
        </style>
        </head><body>$body</body></html>
    """.trimIndent()
}

/** 纯文本按 HTML 转义，避免注入与结构破坏。 */
fun escapeHtml(text: String): String = text
    .replace("&", "&amp;")
    .replace("<", "&lt;")
    .replace(">", "&gt;")
    .replace("\"", "&quot;")
