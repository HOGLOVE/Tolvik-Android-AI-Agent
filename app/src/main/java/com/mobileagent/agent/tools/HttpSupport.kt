package com.mobileagent.agent.tools

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 以可取消的方式执行 OkHttp 请求。
 *
 * 直接用 `execute()` 有两个问题：它阻塞在 IO 线程上不响应协程取消（用户点停止后请求仍在跑，
 * 长连接/大响应会一直占着线程）；而且取消后连接不会关闭，泄漏到连接池。
 * 换成异步 `enqueue` + [suspendCancellableCoroutine]：协程被取消时 `call.cancel()`，
 * 底层 socket 立即中止。
 */
internal suspend fun OkHttpClient.executeCancellable(request: Request): Response =
    suspendCancellableCoroutine { cont ->
        val call = newCall(request)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
            override fun onResponse(call: Call, response: Response) {
                if (!cont.isActive) {
                    // 取消与响应到达竞态：协程已不关心结果，必须自己关掉，否则连接泄漏
                    runCatching { response.close() }
                } else {
                    cont.resume(response) { _, _, _ -> runCatching { response.close() } }
                }
            }

            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) runCatching { cont.resumeWithException(e) }
            }
        })
    }

/** 带限长的响应体读取：最多读 [maxBytes] 字节，按字符边界截断到 [maxChars] 个字符。 */
internal data class CappedBody(val text: String, val truncated: Boolean)

/**
 * 读取响应体上限。[maxBytes] 是内存保护，[maxChars] 是给模型看的长度上限。
 *
 * 之前直接 `source.read(buffer, maxBytes)` 后 `take(maxChars)` 截断，会把代理对/多字节字符
 * 从中间切开（写入历史后成乱码）。这里改成[先解码再看是否需要截断]：截断点向前退到
 * 非高位代理位置，保证不会留下半个字符。
 */
internal fun readCappedBody(
    response: Response,
    maxBytes: Long,
    maxChars: Int
): CappedBody {
    val source = response.body?.source() ?: return CappedBody("", false)
    val buffer = okio.Buffer()
    // Source.read 只保证「读到一个非空结果」，不保证读满请求量：网络流一次往往只给出
    // 当前 TCP 分片（实测首片 7936 字节），单次调用会把 JSON 切在字符串中间。必须循环到
    // maxBytes 或 EOF，否则会得到「既被截断、又没打截断标记」的残缺响应体。
    var read = 0L
    while (read < maxBytes) {
        val n = source.read(buffer, maxBytes - read)
        if (n <= 0L) break // -1 = EOF；0 只在请求量为 0 时出现，防御性退出避免死循环
        read += n
    }
    // 读满不等于截断：仅在源流还有后续字节时标记，peek 不消费数据
    val byteTruncated = buffer.size == maxBytes && source.peek().request(1)
    val charset = response.body?.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
    val raw = buffer.readString(charset)

    if (raw.length <= maxChars) return CappedBody(raw, byteTruncated)

    var cut = maxChars
    // 落在低位代理上就把切点前移，避免留下孤立的高位代理
    if (cut > 0 && Character.isLowSurrogate(raw[cut])) cut -= 1
    return CappedBody(raw.substring(0, cut), true)
}

/** 把 [CappedBody] 渲染成工具输出：截断时补一句提示。 */
internal fun renderCappedBody(body: CappedBody, suffix: String = "\n...(已截断)"): String =
    if (body.truncated) body.text + suffix else body.text

/** 在 IO 线程上执行并渲染成字符串，供各 HTTP 工具复用。 */
internal suspend fun OkHttpClient.executeText(
    request: Request,
    maxBytes: Long,
    maxChars: Int
): Pair<Int, String> = withContext(Dispatchers.IO) {
    executeCancellable(request).use { response ->
        response.code to renderCappedBody(readCappedBody(response, maxBytes, maxChars))
    }
}
