package com.mobileagent.util

/**
 * 全局搜索查询归一化。
 *
 * 需求（UX Batch 1.4）：搜索框每敲一个字符都打一次 DB 太贵，先做防抖；防抖只降低频率，
 * 不解决「用户敲了空格/首尾空白导致命中数为 0」这类无谓查询。
 * 这里把可判定的规则抽成纯函数，方便单测覆盖：
 *  - trim 首尾空白（含全角空格）
 *  - 连续空白折叠成单个空格（多行查询也按单空格处理）
 *  - 全空（含全空白）返回 ""，调用方据此跳过查询
 *
 * 注意：**不做大小写折叠、不去重、不动内部顺序**——中文与混合大小写的匹配语义交给
 * Repository 的 LIKE 决定，这里只做「减少无效查询」的归一化。
 */
object SearchQuery {
    /** 全角空格 U+3000，Android 中文输入法容易带出来。 */
    private const val IDEOGRAPHIC_SPACE = '\u3000'

    fun normalize(raw: String): String {
        if (raw.isEmpty()) return ""
        val sb = StringBuilder(raw.length)
        var pendingSpace = false
        var started = false
        for (ch in raw) {
            val isSpace = ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r' || ch == IDEOGRAPHIC_SPACE
            if (isSpace) {
                // 首个非空字符之前的空白直接丢掉
                if (started) pendingSpace = true
                continue
            }
            if (pendingSpace) {
                sb.append(' ')
                pendingSpace = false
            }
            sb.append(ch)
            started = true
        }
        return sb.toString()
    }

    /** 归一化后是否还值得打 DB。 */
    fun isSearchable(raw: String): Boolean = normalize(raw).isNotEmpty()
}
