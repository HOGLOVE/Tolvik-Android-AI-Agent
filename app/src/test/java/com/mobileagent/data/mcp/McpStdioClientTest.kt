package com.mobileagent.data.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.StringReader

/**
 * readLineBounded：有界按行读取，替换无界 readLine()（防 OOM）。
 *
 * 关键契约：正常行原样返回；超长行安全丢弃到行尾后返回空串 ""（**不是 null**——
 * null 只代表真实 EOF，若超长行返回 null，消费线程的 `?: break` 会误杀仍活着的读线程）；
 * 超长行之后仍能继续读到后续正常行；EOF 无换行返回尾行或 null。
 */
class McpStdioClientTest {

    private fun readerOf(text: String): BufferedReader = StringReader(text).buffered()

    @Test
    fun normalLinesAreReturnedVerbatim() {
        val reader = readerOf("first\nsecond\nthird\n")
        assertEquals("first", readLineBounded(reader, 64))
        assertEquals("second", readLineBounded(reader, 64))
        assertEquals("third", readLineBounded(reader, 64))
        assertNull(readLineBounded(reader, 64))
    }

    @Test
    fun crlfLineEndingIsStripped() {
        val reader = readerOf("hello\r\nworld\r\n")
        assertEquals("hello", readLineBounded(reader, 64))
        assertEquals("world", readLineBounded(reader, 64))
    }

    @Test
    fun eofWithoutTrailingNewlineReturnsLastLine() {
        // EOF 且缓冲区有内容：与 readLine 一致返回该行；下一次调用返回 null。
        val reader = readerOf("tail-no-newline")
        assertEquals("tail-no-newline", readLineBounded(reader, 64))
        assertNull(readLineBounded(reader, 64))
    }

    @Test
    fun eofWithEmptyBufferReturnsNull() {
        assertNull(readLineBounded(readerOf(""), 64))
    }

    @Test
    fun overlongLineIsDiscardedSafelyWithoutOom() {
        // 单行 100_000 字符但 maxChars=64：不累积（否则 StringBuilder 会撑到 100k），
        // 按行丢弃后返回空串；紧随其后的正常行仍能被正确读出。
        val huge = "x".repeat(100_000)
        val reader = readerOf("prefix-ok\n$huge\nafter\n")
        assertEquals("prefix-ok", readLineBounded(reader, 64))
        assertEquals("", readLineBounded(reader, 64))
        assertEquals("超长行之后的正常行必须仍可读", "after", readLineBounded(reader, 64))
    }

    @Test
    fun overlongLineWithNewlineReturnsEmptyAndKeepsReading() {
        // 核心回归：超长行读到 \n 后返回空串 "" 而非 null。
        // 若为 null，McpStdioClient 两个消费线程的 `?: break` 会把活着的进程误判为已退出，
        // 或让 stderr 线程提前停止排空管道导致 server 死锁。空串会被 `isBlank()` 安全跳过，
        // 后续正常行必须仍可读。
        val reader = readerOf("x".repeat(50_000) + "\n" + "next-ok\n")
        assertEquals("", readLineBounded(reader, 128))
        assertEquals("next-ok", readLineBounded(reader, 128))
        assertNull("读完所有行后才是真实 EOF", readLineBounded(reader, 128))
    }

    @Test
    fun manyOverlongLinesDoNotKillReader() {
        // 连续多行超长（模拟恶意 server 刷屏）：每行都返回空串，流保持健康，
        // 最后一行短内容仍能读到，证明读线程不会因超长行提前终止。
        val reader = readerOf((1..5).joinToString("\n") { "L$it".repeat(1_000) } + "\n" + "tail\n")
        repeat(5) { assertEquals("", readLineBounded(reader, 64)) }
        assertEquals("tail", readLineBounded(reader, 64))
    }

    @Test
    fun overlongLineAtEofIsDiscarded() {
        // 超长且以 EOF 结束（无换行）：流确实 ended，返回 null 让消费线程 break 是正确的。
        val reader = readerOf("y".repeat(50_000))
        val result = readLineBounded(reader, 128)
        assertNull(result)
    }

    @Test
    fun lineExactlyAtLimitIsReturned() {
        // 边界：正好 maxChars 个字符应正常返回（不算超长）。
        val line = "z".repeat(32)
        val reader = readerOf("$line\n")
        assertEquals(line, readLineBounded(reader, 32))
    }

    @Test
    fun discardDoesNotLeakIntoNextRead() {
        // 连续两个超长行后跟一个短行，确认丢弃逻辑不串位。
        val reader = readerOf("${"a".repeat(500)}\n${"b".repeat(500)}\nshort\n")
        assertEquals("", readLineBounded(reader, 32))
        assertEquals("", readLineBounded(reader, 32))
        assertEquals("short", readLineBounded(reader, 32))
    }

    @Test
    fun boundedReadNeverExceedsLimitInMemory() {
        // 用较小上限 + 超长输入，验证返回值永远不会超过 maxChars（内存不会随输入膨胀）。
        val reader = readerOf("q".repeat(1_000) + "\n")
        val result = readLineBounded(reader, 16)
        assertTrue(result != null && result.length <= 16) // 超长 → 空串（长度 0），不会膨胀
    }
}
