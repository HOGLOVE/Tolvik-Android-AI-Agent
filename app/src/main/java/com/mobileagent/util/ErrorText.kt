package com.mobileagent.util

/**
 * 把底层异常翻译成用户能懂的话（纯函数，便于单测）。
 *
 * 2026-10-23 从 `agent/AgentRunner.kt` 搬入：它已被 AgentRunner / ChatViewModel /
 * SettingsViewModel 三处跨层共用，是公共错误文案设施，不是 agent 的实现细节。
 *
 * 服务端常把请求体/密钥片段回显在错误里，不能直接展示给用户，
 * 因此先按 HTTP 状态码归类，剩余情况也只取第一行并砍掉 JSON 噪音；
 * 若被砍掉的 JSON 中有可读的 `message`/`msg` 字段，则经脱敏截断后保留，完整响应体仍留在 AppLog。
 */
internal fun humanizeError(error: Exception): String {
    val raw = error.message.orEmpty()
    val code = HTTP_STATUS_PREFIX.find(raw)?.groupValues?.getOrNull(1)
    return when {
        code == "401" || code == "403" ->
            "鉴权失败（$code）：API Key 无效或没有该模型权限。请到 设置 → 模型 检查 Key 与授权。"
        code == "404" ->
            "接口不存在（404）：请检查 设置 → 模型 里的 Base URL 与 API 路径是否填错。"
        code == "429" ->
            "请求过于频繁或额度已用尽（429）：请稍后再试，或到供应商后台查看额度。"
        code == "400" -> buildString {
            // 1.21.16：文案里附上服务端原文的 message 字段。此前只给泛化提示，
            // 结果「日预算超限」与「temperature 不被支持」这类 400 长得一模一样，
            // 只能在日志里翻。原文先脱敏再截断，完整响应体仍在 AppLog。
            append("请求被服务端拒绝（400）：通常是上下文过长或参数不被该模型支持。可在 设置 里调整后重试，或换模型。")
            serverMessageDetail(raw)?.let { append("\n服务端原文：").append(it) }
        }
        code != null && code.toIntOrNull() in 500..599 ->
            "服务端错误（$code）：供应商侧的问题，稍后重试即可。"
        else -> when (error) {
            is java.net.SocketException -> "网络连接被中断（${error.message ?: "socket 错误"}），请重试"
            is java.net.UnknownHostException -> "无法解析服务器地址，请检查网络或 Base URL"
            is java.net.SocketTimeoutException -> "连接超时，请重试"
            else -> {
                val firstLine = raw.lineSequence().firstOrNull().orEmpty()
                val stripped = firstLine
                    // 砍掉服务端回显的请求体/JSON 尾巴：`:` 后面无论紧跟还是隔着空格
                    // 出现的对象字面量都不能进正文（可能含 Key 片段与内部堆栈）。
                    .substringBefore(": {")
                    .substringBefore(":{")
                    .substringBefore('{')
                    .trim()
                val detail = if (stripped.length < firstLine.trim().length) serverMessageDetail(raw) else null
                val combined = when {
                    stripped.isNotBlank() && detail != null -> "$stripped：$detail"
                    stripped.isNotBlank() -> stripped
                    detail != null -> detail
                    else -> null
                }
                combined?.take(200)
                    ?: (error::class.simpleName ?: "未知错误")
            }
        }
    }
}

/** 服务端原文里 message 字段（OpenAI / Moonshot 风格 `{"error":{"message":"..."}}`）。 */
private val HTTP_STATUS_PREFIX = Regex("^HTTP (\\d{3})")

private val SERVER_MESSAGE_FIELD = Regex("\"message\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")

/** 少数供应商用 msg 而不是 message。 */
private val SERVER_MSG_FIELD = Regex("\"msg\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")

/** 原文里可能回显的密钥形态，展示前必须打掉。 */
private val SERVER_SECRETS = listOf(
    Regex("sk-[A-Za-z0-9_\\-]{6,}"),
    Regex("(?i)bearer\\s+[A-Za-z0-9._\\-]{6,}"),
    Regex("(?i)\"(?:api_?key|authorization|x-api-key)\"\\s*:\\s*\"[^\"]*\""),
)

private val SERVER_WHITESPACE = Regex("[\\s\\u00A0]+")

private const val SERVER_DETAIL_MAX_CHARS = 120

/**
 * 从错误原文里抠出服务端真正说了什么，用于 400 这类「泛化文案会让所有错看起来一样」的场景。
 *
 * 只认 message/msg 字段值，没有就返回 null（不回显整个响应体——它常含请求体与 Key 片段）；
 * 取到后先反转义、压成单行，再把密钥形态替换成 `***`，最后截断到 120 字。
 */
private fun serverMessageDetail(raw: String): String? {
    val field = SERVER_MESSAGE_FIELD.find(raw)?.groupValues?.getOrNull(1)
        ?: SERVER_MSG_FIELD.find(raw)?.groupValues?.getOrNull(1)
        ?: return null
    var text = field
        .replace("\\n", " ")
        .replace("\\t", " ")
        .replace("\\\"", "\"")
        .replace("\\\\", "\\")
        .replace(SERVER_WHITESPACE, " ")
        .trim()
    if (text.isBlank()) return null
    SERVER_SECRETS.forEach { text = it.replace(text, "***") }
    return if (text.length > SERVER_DETAIL_MAX_CHARS) {
        text.take(SERVER_DETAIL_MAX_CHARS) + "…"
    } else {
        text
    }
}
