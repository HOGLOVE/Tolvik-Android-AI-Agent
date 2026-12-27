package com.mobileagent.net

import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * 带上限读行（1.23.15）。
 *
 * okio 的 readUtf8Line() 没有上限：服务端吐一条不带换行的超长数据会一直缓冲到 OOM。
 * 这里既要证明「超限会抛、内存有界」，也要证明正常语义与 readUtf8Line() 逐字一致。
 */
class SseLineTest {

    /** 每次只吐 [chunk] 字节的数据源：用来覆盖「一行跨多次读取」「\r\n 被拆开」。 */
    private fun dribble(text: String, chunk: Int = 3): BufferedSource {
        val data = Buffer().writeUtf8(text)
        return object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (data.exhausted()) return -1L
                return data.read(sink, minOf(byteCount, chunk.toLong()))
            }

            override fun timeout(): Timeout = Timeout.NONE
            override fun close() {}
        }.buffer()
    }

    private fun readAll(source: BufferedSource, capped: Boolean, limit: Long = 64): List<String> {
        val out = mutableListOf<String>()
        while (true) {
            val line = (if (capped) source.readUtf8LineCapped(limit) else source.readUtf8Line()) ?: break
            out += line
        }
        return out
    }

    @Test
    fun `与readUtf8Line在各种边界输入上逐字一致`() {
        val inputs = listOf(
            "", "a", "a\n", "a\nb", "a\r\nb\r\n", "\n\n", "\r\n", "x\r", "\r", "a\n\nb\n",
            "data: {\"a\":1}\n\ndata: [DONE]\n\n", "你好\n世界", "end-without-newline"
        )
        for (text in inputs) {
            for (chunk in listOf(1, 2, 3, 7, 4096)) {
                val expected = readAll(dribble(text, chunk), capped = false)
                val actual = readAll(dribble(text, chunk), capped = true)
                assertEquals("输入=${text.replace("\n", "\\n").replace("\r", "\\r")} chunk=$chunk", expected, actual)
            }
        }
    }

    @Test
    fun `空流返回null`() {
        assertNull(Buffer().readUtf8LineCapped(16))
    }

    @Test
    fun `最后一行没有换行时仍返回`() {
        val source = Buffer().writeUtf8("tail")
        assertEquals("tail", source.readUtf8LineCapped(16))
        assertNull(source.readUtf8LineCapped(16))
    }

    @Test
    fun `恰好等于上限的一行允许通过`() {
        val source = dribble("12345678\nrest\n", chunk = 2)
        assertEquals("12345678", source.readUtf8LineCapped(8))
        assertEquals("rest", source.readUtf8LineCapped(8))
    }

    @Test
    fun `超过上限一个字节就抛`() {
        val source = dribble("123456789\n", chunk = 2)
        val error = runCatching { source.readUtf8LineCapped(8) }.exceptionOrNull()
        assertTrue("应抛 IOException：$error", error is IOException)
    }

    @Test
    fun `没有换行的超长数据在上限处就抛而不是缓冲到内存耗尽`() {
        var produced = 0L
        // 无限数据源：永远只吐 'x'，从不出现换行
        val infinite = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long {
                val n = minOf(byteCount, 1024L).toInt()
                sink.write(ByteArray(n) { 'x'.code.toByte() })
                produced += n
                return n.toLong()
            }

            override fun timeout(): Timeout = Timeout.NONE
            override fun close() {}
        }.buffer()

        val error = runCatching { infinite.readUtf8LineCapped(100) }.exceptionOrNull()

        assertTrue(error is IOException)
        // 内存有界：只会多读一个 okio 分段（8 KiB）量级，绝不是无限
        assertTrue("读取量应有界，实际 $produced", produced < 100 + 16 * 1024)
    }

    @Test
    fun `多字节字符按字节计上限而行内容保持完整`() {
        // 「你好」UTF-8 共 6 字节
        val source = dribble("你好\n", chunk = 1)
        assertEquals("你好", source.readUtf8LineCapped(6))
        val tooShort = runCatching { dribble("你好\n", chunk = 1).readUtf8LineCapped(5) }.exceptionOrNull()
        assertTrue(tooShort is IOException)
    }

    @Test
    fun `非法上限直接拒绝`() {
        val error = runCatching { Buffer().readUtf8LineCapped(0) }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
    }
}
