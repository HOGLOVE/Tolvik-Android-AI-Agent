package com.mobileagent.agent.tools

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HttpSupportTest {

    private fun responseOf(text: String): Response = Response.Builder()
        .request(Request.Builder().url("https://example.com/x").build())
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .body(text.toResponseBody("text/plain".toMediaType()))
        .build()

    @Test
    fun shortBodyIsNotTruncated() {
        val body = readCappedBody(responseOf("hello"), maxBytes = 100, maxChars = 10)

        assertEquals("hello", body.text)
        assertFalse(body.truncated)
        assertEquals("hello", renderCappedBody(body))
    }

    @Test
    fun longBodyTruncatedToMaxChars() {
        val body = readCappedBody(responseOf("a".repeat(50)), maxBytes = 100, maxChars = 10)

        assertEquals(10, body.text.length)
        assertTrue(body.truncated)
        assertTrue(renderCappedBody(body).endsWith("(已截断)"))
    }

    @Test
    fun truncationDoesNotSplitSurrogatePair() {
        // 每个 emoji 占 2 个 Char：maxChars=3 落在代理对中间，必须退到 2
        val emoji = "\uD83D\uDE00" // 😀
        val body = readCappedBody(responseOf(emoji.repeat(5)), maxBytes = 100, maxChars = 3)

        assertTrue(body.truncated)
        assertEquals(emoji, body.text)
        assertFalse(
            "截断结果不能留下孤立的高位代理",
            body.text.isNotEmpty() && Character.isHighSurrogate(body.text.last())
        )
    }

    @Test
    fun byteLimitTruncationIsMarkedBeforeCharLimit() {
        val body = readCappedBody(responseOf("a".repeat(5235)), maxBytes = 1024, maxChars = 100000)

        assertEquals(1024, body.text.length)
        assertTrue(body.truncated)
        assertTrue(renderCappedBody(body).endsWith("(已截断)"))
    }

    @Test
    fun exactByteLimitAtEofIsNotTruncated() {
        val text = "a".repeat(1024)
        val body = readCappedBody(responseOf(text), maxBytes = 1024, maxChars = 100000)

        assertEquals(text, body.text)
        assertFalse(body.truncated)
        assertEquals(text, renderCappedBody(body))
    }

    @Test
    fun utf8ByteLimitTruncationIsMarkedBeforeCharLimit() {
        val body = readCappedBody(responseOf("界".repeat(2000)), maxBytes = 1024, maxChars = 100000)

        assertTrue(body.text.length < 100000)
        assertTrue(body.truncated)
        assertTrue(renderCappedBody(body).endsWith("(已截断)"))
    }

    @Test
    fun emptyBodyGivesEmptyText() {
        val body = readCappedBody(responseOf(""), maxBytes = 100, maxChars = 10)

        assertEquals("", body.text)
        assertFalse(body.truncated)
    }

    /**
     * 每次 read 最多吐 [chunk] 字节的源，模拟网络流按 TCP 分片到达。
     * 真机证据：模型目录响应首片 7936 字节，旧实现只读这一片就返回，
     * 得到「既被截断又没标记」的残缺 JSON，插件报 Unterminated string literal。
     */
    private fun chunkedSource(data: ByteArray, chunk: Int): Source = object : Source {
        private var offset = 0

        override fun read(sink: Buffer, byteCount: Long): Long {
            if (offset >= data.size) return -1L
            val n = minOf(byteCount, chunk.toLong(), (data.size - offset).toLong()).toInt()
            sink.write(data, offset, n)
            offset += n
            return n.toLong()
        }

        override fun timeout(): Timeout = Timeout.NONE

        override fun close() = Unit
    }

    private fun responseOfChunked(text: String, chunk: Int): Response {
        val data = text.toByteArray(Charsets.UTF_8)
        val source: BufferedSource = chunkedSource(data, chunk).buffer()
        return Response.Builder()
            .request(Request.Builder().url("https://example.com/x").build())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(source.asResponseBody(null, data.size.toLong()))
            .build()
    }

    @Test
    fun fragmentedBodyIsReadToEofNotJustFirstChunk() {
        // 200KB 的 JSON，首片仅 7936 字节：必须循环读到 EOF，否则 JSON 被切在字符串中间
        val json = buildString {
            append("{\"data\":[")
            var i = 0
            while (length < 200_000) {
                append("{\"id\":\"model-").append(i++).append("\",\"name\":\"测试模型\",\"ctx\":128000},")
            }
            append("{}]}")
        }
        val body = readCappedBody(
            responseOfChunked(json, chunk = 7936),
            maxBytes = 1024L * 1024L,
            maxChars = 256 * 1024
        )

        assertEquals("分片响应必须被完整读出，不能只留首个 TCP 分片", json, body.text)
        assertFalse("未超过任何上限时不应标记截断", body.truncated)
    }

    @Test
    fun fragmentedBodyTruncatedAtByteLimitIsMarked() {
        val text = "a".repeat(50_000)
        val body = readCappedBody(responseOfChunked(text, chunk = 7936), maxBytes = 40_000, maxChars = 256 * 1024)

        assertEquals(40_000, body.text.length)
        assertTrue("超过字节上限必须标记截断", body.truncated)
        assertTrue(renderCappedBody(body).endsWith("(已截断)"))
    }

    @Test
    fun fragmentedBodyExactEofAtByteLimitIsNotTruncated() {
        val text = "a".repeat(40_000)
        val body = readCappedBody(responseOfChunked(text, chunk = 7936), maxBytes = 40_000, maxChars = 256 * 1024)

        assertEquals(text, body.text)
        assertFalse("恰好读满且已到 EOF，不是截断", body.truncated)
    }
}
