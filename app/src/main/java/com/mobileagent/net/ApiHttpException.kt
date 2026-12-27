package com.mobileagent.net

import java.io.IOException

/** 保留 HTTP 状态与 Retry-After 元数据，供 Key 池准确执行冷却与安全换 Key。 */
internal class ApiHttpException(
    val statusCode: Int,
    val retryAfterMs: Long?,
    val allowKeyRotation: Boolean = true,
    message: String
) : IOException(message)

/** Retry-After 同时支持 delta-seconds 与 RFC 1123 HTTP-date。 */
internal fun parseRetryAfterMillis(value: String?, nowEpochMs: Long = System.currentTimeMillis()): Long? {
    val raw = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    raw.toLongOrNull()?.let { seconds ->
        if (seconds < 0) return null
        return runCatching { Math.multiplyExact(seconds, 1_000L) }.getOrElse { Long.MAX_VALUE }
    }
    return runCatching {
        val instant = java.time.ZonedDateTime.parse(
            raw,
            java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME
        ).toInstant().toEpochMilli()
        (instant - nowEpochMs).coerceAtLeast(0L)
    }.getOrNull()
}
