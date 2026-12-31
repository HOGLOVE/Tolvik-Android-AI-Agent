package com.mobileagent.net

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.IOException
/**
 * 清洗 Base URL（纯函数，便于单测）。
 *
 * 用户从网页或聊天里复制地址，常带换行、制表符、全角空格或零宽空格。host 里只要混进
 * 一个空白字符，OkHttp 就抛 `IllegalArgumentException: Invalid URL host: "api-xxx. cn"`，
 * 界面上是一句英文底层文案，用户看不出该改哪里。实测（okhttp 4.12 / JVM）：
 * 半角空格、制表符、换行、全角空格 U+3000 都会触发，零宽空格 U+200B 不报错但会污染 host。
 * 这里统一抹掉全部空白与零宽字符，再去掉尾部 `/`（与原 trimEnd('/') 行为一致）。
 */
internal fun sanitizeBaseUrl(raw: String): String {
    if (raw.isEmpty()) return raw
    val cleaned = StringBuilder(raw.length)
    for (ch in raw) {
        when (ch) {
            '\u200B', '\u200C', '\u200D', '\uFEFF' -> Unit
            else -> if (!ch.isWhitespace()) cleaned.append(ch)
        }
    }
    return cleaned.toString().trimEnd('/')
}

/**
 * 清洗 API Key（纯函数，便于单测）。
 *
 * 对齐 [sanitizeBaseUrl]：抹掉全部空白字符（含换行、制表符、半角/全角空格、NBSP）
 * 与零宽字符（U+200B/U+200C/U+200D/U+FEFF）；若用户从 curl/文档整段复制了
 * `Bearer sk-xxx`，自动剥离 `Bearer ` 前缀，避免拼出 `Bearer Bearer sk-xxx` 或触发 OkHttp 校验异常。
 */
internal fun sanitizeApiKey(raw: String): String {
    if (raw.isEmpty()) return raw
    val trimmed = raw.trim()
    val withoutBearer = if (
        trimmed.length >= 7 &&
        trimmed.substring(0, 6).equals("bearer", ignoreCase = true) &&
        trimmed[6].isWhitespace()
    ) {
        trimmed.substring(6)
    } else {
        raw
    }
    val cleaned = StringBuilder(withoutBearer.length)
    for (ch in withoutBearer) {
        when (ch) {
            '\u200B', '\u200C', '\u200D', '\uFEFF' -> Unit
            else -> if (!ch.isWhitespace()) cleaned.append(ch)
        }
    }
    return cleaned.toString()
}

/**
 * 检查清洗后的 API Key 是否含 HTTP Header 非法字符（非 ASCII 可见字符 0x21..0x7E）。
 * 返回第一个非法字符；全部合法返回 null。
 */
internal fun findInvalidApiKeyChar(key: String): Char? =
    key.firstOrNull { ch -> ch.code < 0x21 || ch.code > 0x7E }

/** 从一行 SSE 文本提取 data 负载；非 data 行或空负载返回 null。 */
internal fun ssePayload(line: String): String? {
    if (!line.startsWith("data:")) return null
    return line.removePrefix("data:").trim().ifEmpty { null }
}

/**
 * 提取流式响应里夹带的错误对象。
 *
 * 之前这里只解析 `choices`：服务端在流中途返回 `{"error":{"message":"…"}}`（额度用尽、
 * 上下文超长、内容审核等）时，`StreamResponse` 因 `ignoreUnknownKeys` 丢掉整个字段，
 * choices 为空 → 这一块被当作「合法但无内容」跳过 → 用户看到空回复，且没有任何错误提示。
 *
 * 兼容三种形态：`{"error":"文本"}`、`{"error":{"message":"…"}}`、只有 `{"error":{"type":"…"}}`。
 * `"error": null` 视为无错误（部分服务端会显式带上）。
 */
internal fun streamFailureDetail(data: String, json: Json): String? {
    val obj = runCatching { json.parseToJsonElement(data) as? JsonObject }.getOrNull() ?: return null
    val error = obj["error"] ?: return null
    if (error is JsonNull) return null
    val detail = when (error) {
        is JsonPrimitive -> error.contentOrNull?.takeIf { it.isNotBlank() }
        is JsonObject ->
            (error["message"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: (error["type"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        else -> null
    }
    // error 字段存在但掏不出文本：仍算错误，不能说「没消息就是成功」
    return detail ?: "服务端返回错误（未提供原因）"
}

/**
 * 干净断流判定（纯函数，1.20.0）：既没收到 `[DONE]` 也没收到 `finish_reason` → 判截断。
 *
 * 不发 `[DONE]` 的服务端只要 OpenAI 兼容就会发 finish_reason；两者皆缺说明流在
 * 正常收尾前被掐断（中转站超时、弱网 FIN），不能把半截回复当完整回复交付。
 */
internal fun isStreamTruncated(sawDone: Boolean, finishReason: String?): Boolean =
    !sawDone && finishReason == null

internal const val VIDEO_POLL_MAX_TRANSIENT_ERRORS = 3
internal const val API_JSON_MAX_BYTES = 16L * 1024L * 1024L
internal const val ERROR_BODY_MAX_BYTES = 1L * 1024L * 1024L
internal const val IMAGE_JSON_MAX_BYTES = 32L * 1024L * 1024L
internal const val VIDEO_JSON_MAX_BYTES = 16L * 1024L * 1024L
internal const val IMAGE_MEDIA_MAX_BYTES = 32L * 1024L * 1024L
internal const val VIDEO_MEDIA_MAX_BYTES = 128L * 1024L * 1024L

internal fun readBodyBounded(response: okhttp3.Response, maxBytes: Long): String {
    val body = response.body ?: return ""
    val source = body.source()
    val buf = okio.Buffer()
    var remaining = maxBytes + 1L
    while (remaining > 0L) {
        val read = source.read(buf, minOf(remaining, 8192L))
        if (read < 0L) break
        remaining -= read
    }
    if (buf.size > maxBytes) {
        throw IOException("响应体超过 ${maxBytes / 1024 / 1024} MB 上限")
    }
    return buf.readUtf8()
}

internal fun readBytesBounded(response: okhttp3.Response, maxBytes: Long): ByteArray {
    val body = response.body ?: return ByteArray(0)
    val source = body.source()
    val buf = okio.Buffer()
    var remaining = maxBytes + 1L
    while (remaining > 0L) {
        val read = source.read(buf, minOf(remaining, 8192L))
        if (read < 0L) break
        remaining -= read
    }
    if (buf.size > maxBytes) {
        throw IOException("响应体超过 ${maxBytes / 1024 / 1024} MB 上限")
    }
    return buf.readByteArray()
}
