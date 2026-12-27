package com.mobileagent.util

/**
 * 解析「多行 key: value」形式的额外请求头文本（MCP / 插件 HTTP 工具 / 模型请求共用）。
 *
 * 规则（与三处历史实现逐字一致，2026-10-23 收敛为单份）：
 * - 每行一条；第一个 `:` 前是 key、后面全是 value（value 里的冒号不切）；
 * - 无冒号或 key 为空的行整行丢弃；key/value 各自 trim；
 * - 同名 key 后行覆盖前行（toMap 语义）。
 */
private val VALID_HEADER_NAME = Regex("^[!#\$%&'*+\\-.^_`|~0-9A-Za-z]+$")

internal fun parseHeaders(raw: String): Map<String, String> =
    raw.lineSequence()
        .mapNotNull { line ->
            val index = line.indexOf(':')
            if (index <= 0) null else line.substring(0, index).trim() to line.substring(index + 1).trim()
        }
        .filter { (k, v) ->
            k.isNotEmpty() &&
                VALID_HEADER_NAME.matches(k) &&
                v.none { c -> c == '\u0000' || c == '\r' || c == '\n' }
        }
        .toMap()
