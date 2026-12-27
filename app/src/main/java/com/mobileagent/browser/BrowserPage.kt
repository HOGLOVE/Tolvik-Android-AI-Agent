package com.mobileagent.browser

/**
 * 一次页面加载完成后对外暴露的页面状态（1.21.24）。
 *
 * 刻意不带 WebView 引用：工具层只拿到纯数据，避免把 View 生命周期漏进模型上下文。
 */
internal data class BrowserPage(
    val url: String = "",
    val title: String = "",
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    /** 最近一次成功取快照的墙钟时间（毫秒），0 = 还没取过。 */
    val lastSnapshotAt: Long = 0L,
    /** 加载失败时的可读原因，成功为空串。 */
    val error: String = ""
) {
    val ok: Boolean get() = error.isEmpty() && url.isNotEmpty()

    /** 一行摘要，给工具结果开头用。 */
    fun summary(): String = buildString {
        append("page: ")
        append(if (url.isEmpty()) "(空白页)" else url)
        if (title.isNotEmpty()) {
            append(" | ")
            append(title)
        }
        if (error.isNotEmpty()) {
            append(" | 错误: ")
            append(error)
        }
    }
}
