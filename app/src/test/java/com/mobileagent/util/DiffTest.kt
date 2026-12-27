package com.mobileagent.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiffTest {

    @Test
    fun `same text has no diff`() {
        val p = lineDiff("a\nb\nc", "a\nb\nc")
        assertTrue(p.isEmpty)
        assertTrue(p.hunks.isEmpty())
    }

    @Test
    fun `single line change is del then add`() {
        val p = lineDiff("a\nb\nc", "a\nB\nc")
        assertEquals(1, p.addedLines)
        assertEquals(1, p.deletedLines)
        assertFalse(p.isEmpty)

        val lines = p.hunks.single().lines
        // 上下文 + 删 + 增 + 上下文
        assertEquals(listOf("a", "b", "B", "c"), lines.map { it.text })
        assertEquals(
            listOf(
                DiffLine.Kind.CONTEXT,
                DiffLine.Kind.DEL,
                DiffLine.Kind.ADD,
                DiffLine.Kind.CONTEXT
            ),
            lines.map { it.kind }
        )
        assertEquals(2, lines[1].oldLine)
        assertNull(lines[1].newLine)
        assertEquals(2, lines[2].newLine)
        assertNull(lines[2].oldLine)
    }

    @Test
    fun `append only reports add`() {
        val p = lineDiff("a\nb", "a\nb\nc\nd")
        assertEquals(2, p.addedLines)
        assertEquals(0, p.deletedLines)
        val lines = p.hunks.single().lines
        // 原有 2 行都在 3 行上下文窗口内，所以都是 CONTEXT；新增的 2 行才是 ADD
        assertEquals(
            listOf(
                DiffLine.Kind.CONTEXT,
                DiffLine.Kind.CONTEXT,
                DiffLine.Kind.ADD,
                DiffLine.Kind.ADD
            ),
            lines.map { it.kind }
        )
        // 新增行没有旧行号
        assertNull(lines[2].oldLine)
    }

    @Test
    fun `delete only reports del`() {
        val p = lineDiff("a\nb\nc\nd", "a\nd")
        assertEquals(0, p.addedLines)
        assertEquals(2, p.deletedLines)
    }

    @Test
    fun `empty to content is all add`() {
        val p = lineDiff("", "x\ny")
        assertEquals(2, p.addedLines)
        assertEquals(0, p.deletedLines)
    }

    @Test
    fun `trailing newline does not create phantom line`() {
        // 末尾换行只表示「以换行结尾」，不该被算成额外一行差异
        val p = lineDiff("a\nb\n", "a\nb\n")
        assertTrue(p.isEmpty)
        val q = lineDiff("a\nb\n", "a\nc\n")
        assertEquals(1, q.addedLines)
        assertEquals(1, q.deletedLines)
    }

    @Test
    fun `crlf and lf are treated equal`() {
        val p = lineDiff("a\r\nb", "a\nb")
        assertTrue(p.isEmpty)
    }

    @Test
    fun `distant changes become separate hunks`() {
        val old = (1..40).joinToString("\n") { "line$it" }
        val new = old
            .replace("line2\n", "line2X\n")
            .replace("line39", "line39X")
        val p = lineDiff(old, new)
        assertEquals(2, p.hunks.size)
        assertEquals(2, p.addedLines)
        assertEquals(2, p.deletedLines)
    }

    @Test
    fun `nearby changes merge into one hunk`() {
        val p = lineDiff("1\n2\n3\n4\n5\n6\n7\n8", "1\n2X\n3\n4\n5\n6\n7\n8X")
        assertEquals(1, p.hunks.size)
        assertEquals(2, p.addedLines)
        assertEquals(2, p.deletedLines)
    }

    @Test
    fun `hunk lines keep original line numbers`() {
        val old = (1..10).joinToString("\n") { "l$it" }
        val new = old.replace("l5", "l5X")
        val p = lineDiff(old, new)
        val lines = p.hunks.single().lines
        val del = lines.single { it.kind == DiffLine.Kind.DEL }
        val add = lines.single { it.kind == DiffLine.Kind.ADD }
        assertEquals(5, del.oldLine)
        assertEquals(5, add.newLine)
        // 第一行上下文应是第 2 行（改动行 5 - 3 行上下文）
        assertEquals("l2", lines.first().text)
        assertEquals(2, lines.first().oldLine)
    }

    @Test
    fun `context zero keeps only changed lines`() {
        val p = lineDiff("a\nb\nc", "a\nB\nc", context = 0)
        val lines = p.hunks.single().lines
        assertEquals(2, lines.size)
        assertTrue(lines.none { it.kind == DiffLine.Kind.CONTEXT })
    }

    @Test
    fun `long lines are truncated`() {
        val long = "x".repeat(500)
        val p = lineDiff(long, long + "y")
        assertTrue(p.hunks.single().lines.first().text.length < 300)
    }

    @Test
    fun `oversized diff is degraded`() {
        val old = (1..(DIFF_MAX_LINES + 10)).joinToString("\n")
        val p = lineDiff(old, "")
        assertTrue(p.degraded)
        assertTrue(p.hunks.isEmpty())
        assertEquals(DIFF_MAX_LINES + 10, p.deletedLines)
    }

    @Test
    fun `renderUnifiedDiff has headers and hunk marker`() {
        val text = renderUnifiedDiff("a\nb\nc", "a\nB\nc", "f.txt", "f.txt")
        assertTrue(text.startsWith("--- f.txt\n+++ f.txt"))
        assertTrue(text.contains("@@ -"))
        assertTrue(text.contains("-b"))
        assertTrue(text.contains("+B"))
    }

    @Test
    fun `renderUnifiedDiff empty when unchanged`() {
        assertEquals("", renderUnifiedDiff("a", "a"))
    }

    @Test
    fun `renderUnifiedDiff degraded summary`() {
        val old = (1..(DIFF_MAX_LINES + 1)).joinToString("\n")
        val text = renderUnifiedDiff(old, "")
        assertTrue(text.contains("整文件替换"))
        assertFalse(text.contains("@@ -1,"))
    }

    @Test
    fun `long line in render is truncated not exploded`() {
        val text = renderUnifiedDiff("", "y".repeat(1000))
        // 只有一行以单个 '+' 开头（"+++ b" 是文件头，不能算进去）
        val added = text.lines().count { it.startsWith("+") && !it.startsWith("+++") }
        assertEquals(1, added)
        assertTrue(text.lines().single { it.startsWith("+") && !it.startsWith("+++") }.length < 300)
    }
}
