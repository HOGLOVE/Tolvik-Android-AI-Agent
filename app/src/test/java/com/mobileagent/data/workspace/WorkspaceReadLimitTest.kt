package com.mobileagent.data.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WorkspaceReadLimitTest {

    @get:Rule
    val folder = TemporaryFolder()

    // ---- 纯函数部分 ----

    @Test
    fun `size at limit is allowed`() {
        assertFalse(WorkspaceReadLimit.exceeds(WorkspaceReadLimit.MAX_TEXT_BYTES, WorkspaceReadLimit.MAX_TEXT_BYTES))
    }

    @Test
    fun `size over limit is rejected`() {
        assertTrue(WorkspaceReadLimit.exceeds(WorkspaceReadLimit.MAX_TEXT_BYTES + 1, WorkspaceReadLimit.MAX_TEXT_BYTES))
    }

    @Test
    fun `error message names the path and the limit`() {
        val message = WorkspaceReadLimit.tooLargeError("big.txt", 8L * 1024 * 1024)
        assertTrue(message.contains("big.txt"))
        assertTrue(message.contains("8MB"))
    }

    @Test
    fun `checkReadSize returns null when within limit`() {
        assertEquals(null, checkReadSize("a.txt", 10, 100))
    }

    @Test
    fun `readUpTo stops at the limit instead of reading everything`() {
        val data = ByteArray(500) { 'x'.code.toByte() }
        val read = data.inputStream().use { readUpTo(it, 100) }
        assertEquals(100, read.size)
    }

    @Test
    fun `readUpTo reads all when under the limit`() {
        val data = ByteArray(50) { 'y'.code.toByte() }
        val read = data.inputStream().use { readUpTo(it, 100) }
        assertEquals(50, read.size)
        assertEquals("y".repeat(50), String(read))
    }

    // ---- InternalWorkspace 集成 ----

    private fun workspace(): InternalWorkspace =
        InternalWorkspace(folder.newFolder("ws"), "测试")

    @Test
    fun `reads normal text file`() {
        val ws = workspace()
        assertTrue(ws.write("a.txt", "hello").isSuccess)
        assertEquals("hello", ws.read("a.txt").getOrThrow())
    }

    @Test
    fun `readTextSlice streams requested line range and reports total lines`() {
        val ws = workspace()
        assertTrue(ws.write("large.txt", (1..20).joinToString("\n") { "line-$it" }).isSuccess)
        val slice = ws.readTextSlice("large.txt", startLine = 7, endLine = 9, maxChars = 100).getOrThrow()
        assertEquals("line-7\nline-8\nline-9", slice.content)
        assertEquals(7, slice.startLine)
        assertEquals(9, slice.endLine)
        assertEquals(20, slice.totalLines)
        assertFalse(slice.truncated)
    }

    @Test
    fun `readTextSlice caps content without claiming later lines`() {
        val ws = workspace()
        assertTrue(ws.write("large.txt", "abcdefghij\nsecond-line\nthird-line").isSuccess)
        val slice = ws.readTextSlice("large.txt", maxChars = 5).getOrThrow()
        assertEquals("abcde", slice.content)
        assertEquals(1, slice.endLine)
        assertEquals(3, slice.totalLines)
        assertTrue(slice.truncated)
    }

    @Test
    fun `rejects text file over the limit`() {
        val ws = InternalWorkspace(folder.root)
        assertTrue(ws.write("big.txt", "x".repeat(200)).isSuccess)
        // 把上限压到 100 才能在小临时目录里造出超限文件（8MB 测试太慢）
        val result = InternalWorkspace(folder.root, textLimit = 100).read("big.txt")
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("big.txt"))
    }

    @Test
    fun `readUpToText refuses oversized file before allocating`() {
        val file = File(folder.root, "huge.txt").apply { writeText("x".repeat(300)) }
        val failure = runCatching { readUpToText(file, 100, "huge.txt") }
        assertTrue(failure.isFailure)
        assertTrue(failure.exceptionOrNull()!!.message!!.contains("huge.txt"))
    }

    @Test
    fun `readUpToText reads within limit`() {
        val file = File(folder.root, "ok.txt").apply { writeText("abc") }
        assertEquals("abc", readUpToText(file, 100, "ok.txt"))
    }
}
