package com.mobileagent.net

import okio.BufferedSource
import java.io.IOException

/**
 * SSE 单行上限（1.23.15）。一行就是一个 data 帧：正常的 token 增量远小于此；
 * 上限放到 8 MiB 是为了不误伤「一次吐出整段回答 / 内联 base64 图片」的兼容端点，
 * 同时与插件宿主的流式总量上限（8 MiB）对齐。
 */
internal const val MAX_SSE_LINE_BYTES = 8L * 1024 * 1024

/**
 * 读一行 UTF-8，带长度上限。
 *
 * okio 的 `readUtf8Line()` 没有上限：服务端（或中间代理）吐一条不带换行的超长数据，
 * 它会一直缓冲到内存耗尽。这里在 [limit] 字节内找不到换行就抛 [IOException]，
 * 最多只会多缓冲 [limit] 字节加一个 okio 分段。
 *
 * 其余语义与 `readUtf8Line()` 完全一致：
 * - 以 `\n` 或 `\r\n` 结尾：返回不含换行的内容；
 * - 流结束时最后一行没有换行：返回这一行；
 * - 流已结束且没有剩余：返回 null。
 *
 * 恰好 [limit] 字节的一行（不含换行）允许通过。
 */
internal fun BufferedSource.readUtf8LineCapped(limit: Long = MAX_SSE_LINE_BYTES): String? {
    require(limit in 1 until Long.MAX_VALUE) { "limit 非法: $limit" }
    // 在前 limit+2 字节里找换行：兼容恰好 limit 字节内容后跟 \r\n（\n 位于索引 limit+1）。
    val scanLimit = if (limit <= Long.MAX_VALUE - 2) limit + 2 else Long.MAX_VALUE
    val newline = indexOf('\n'.code.toByte(), 0L, scanLimit)
    if (newline != -1L) {
        if (newline <= limit || (newline == limit + 1 && buffer[limit] == '\r'.code.toByte())) {
            return readUtf8Line()
        }
        throw IOException("SSE 单行超过 $limit 字节，已中止（服务端响应异常）")
    }
    // 范围内没有换行：要么缓冲区已有 limit+1 字节（行太长），要么流结束了（最后一行没有换行）
    if (request(limit + 1)) {
        throw IOException("SSE 单行超过 $limit 字节，已中止（服务端响应异常）")
    }
    return if (exhausted()) null else readUtf8()
}
