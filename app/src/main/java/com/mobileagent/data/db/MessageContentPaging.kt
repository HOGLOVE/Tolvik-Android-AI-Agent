package com.mobileagent.data.db

import com.mobileagent.model.MessageEntity

/**
 * [ToolResultPagingSql] 的等价内存实现（1.23.33 融合修订版）。
 *
 * 真实存储走 SQLite（见 MessageDao 上的 @Query）；子代理与 JVM 测试用的内存态
 * 必须与 SQL **同语义**，否则「测试过了、真机分页错位」。语义要点：
 * - SQLite 的 length()/substr() 按 **Unicode 码点** 计数，Kotlin String 按 UTF-16；
 *   这里统一用 codePointCount / offsetByCodePoints 对齐；
 * - 前缀 UTF-16 长度用于把 UTF-16 偏移换算成码点偏移（代理对边界）；
 * - 搜索只返回有界窗口，绝不把完整正文交给调用方。
 *
 * 只有这一份实现：InMemoryChatStore 与测试替身都委托到这里。
 */
internal object MessageContentPaging {

    fun meta(message: MessageEntity?): MessageContentMeta? {
        val m = message ?: return null
        val cp = m.content.codePointCount(0, m.content.length)
        return MessageContentMeta(
            id = m.id,
            sessionId = m.sessionId,
            role = m.role,
            name = m.name,
            status = m.status,
            codePointTotal = cp,
            supplementaryTotal = m.content.length - cp
        )
    }

    fun prefixUtf16Length(message: MessageEntity?, sessionId: Long, cpCount: Int): Int? {
        val text = message?.takeIf { it.sessionId == sessionId }?.content ?: return null
        val totalCp = text.codePointCount(0, text.length)
        if (cpCount <= 0) return 0
        if (cpCount >= totalCp) return text.length
        return text.offsetByCodePoints(0, cpCount)
    }

    /** startCp 为 1-based，与 SQLite substr 一致；会话不匹配与不存在同样返回 null。 */
    fun range(message: MessageEntity?, sessionId: Long, startCp: Int, cpCount: Int): String? {
        val text = message?.takeIf { it.sessionId == sessionId }?.content ?: return null
        val totalCp = text.codePointCount(0, text.length)
        if (startCp < 1 || cpCount <= 0 || startCp > totalCp + 1) return ""
        val begin = text.offsetByCodePoints(0, (startCp - 1).coerceAtMost(totalCp))
        val remainingCp = text.codePointCount(begin, text.length)
        val end = text.offsetByCodePoints(begin, cpCount.coerceAtMost(remainingCp))
        return text.substring(begin, end)
    }

    fun previews(
        messages: List<MessageEntity>,
        sessionId: Long,
        pattern: String,
        needle: String,
        backoff: Int,
        windowChars: Int,
        limit: Int
    ): List<MessageSearchHit> {
        val keyword = unescapeLikePattern(pattern)
        // SQLite LIKE 只对 ASCII 大小写不敏感；这里同口径折叠，避免内存态与 SQL 语义漂移。
        val needleLower = asciiLower(keyword)
        return messages.filter { it.sessionId == sessionId && asciiLower(it.content).contains(needleLower) }
            .sortedWith(
                compareByDescending<MessageEntity> { it.createdAt }
                    .thenByDescending { it.id }
            )
            .take(limit)
            .map { m ->
                val text = m.content
                val totalCp = text.codePointCount(0, text.length)
                val matchCp = asciiLower(text).indexOf(asciiLower(needle))
                    .takeIf { it >= 0 }
                    ?.let { text.codePointCount(0, it) }
                    ?: 0
                val startCp = (matchCp + 1 - backoff).coerceAtLeast(1)
                val begin = text.offsetByCodePoints(0, (startCp - 1).coerceAtMost(totalCp))
                val remainingCp = text.codePointCount(begin, text.length)
                val end = text.offsetByCodePoints(begin, windowChars.coerceAtMost(remainingCp))
                MessageSearchHit(
                    id = m.id,
                    role = m.role,
                    name = m.name,
                    createdAt = m.createdAt,
                    codePointTotal = totalCp,
                    windowStartCp = startCp,
                    window = text.substring(begin, end)
                )
            }
    }

    private fun unescapeLikePattern(pattern: String): String {
        val inner = pattern.removePrefix("%").let { s ->
            if (s.endsWith("%") && !isEscapedEnd(s)) s.dropLast(1) else s
        }
        val sb = StringBuilder(inner.length)
        var i = 0
        while (i < inner.length) {
            val ch = inner[i]
            if (ch == '\\' && i + 1 < inner.length) {
                sb.append(inner[i + 1])
                i += 2
            } else {
                sb.append(ch)
                i++
            }
        }
        return sb.toString()
    }

    private fun isEscapedEnd(s: String): Boolean {
        var backslashes = 0
        var idx = s.length - 2
        while (idx >= 0 && s[idx] == '\\') {
            backslashes++
            idx--
        }
        return backslashes % 2 == 1
    }

    /** 只折叠 ASCII 大小写（与 SQLite LIKE/lower 同口径）；逐字符映射，偏移不变。 */
    private fun asciiLower(text: String): String {
        val sb = StringBuilder(text.length)
        for (i in 0 until text.length) {
            val c = text[i]
            sb.append(if (c in 'A'..'Z') (c.code + 32).toChar() else c)
        }
        return sb.toString()
    }
}