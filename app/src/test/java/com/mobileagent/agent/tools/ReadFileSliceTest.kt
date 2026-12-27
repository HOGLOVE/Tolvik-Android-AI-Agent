package com.mobileagent.agent.tools

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * read_file 行段渲染的纯逻辑测试。
 *
 * 大文件采用明确的 startLine/endLine 续读协议；超出 16,000 字符时输出真实行号与下一段起始行。
 */
class ReadFileSliceTest {

    private val text = "alpha\nbeta\ngamma\ndelta\nepsilon"

    @Test
    fun wholeFileWithinCapHasNoPrefixOrSuffix() {
        val out = renderReadSlice(text, startLine = null, endLine = null, maxChars = 60000)
        assertEquals(text, out)
    }

    @Test
    fun trailingNewlineDoesNotCountAsExtraLine() {
        val withEol = "$text\n"
        val out = renderReadSlice(withEol, startLine = null, endLine = null, maxChars = 60000)
        assertEquals(withEol, out) // 全量时原样返回，不引入前缀
        val sliced = renderReadSlice(withEol, startLine = 1, endLine = 2, maxChars = 60000)
        assertEquals("[行 1–2/共 5 行]\nalpha\nbeta", sliced)
    }

    @Test
    fun sliceReportsItsRangeWhenPartial() {
        val out = renderReadSlice(text, startLine = 2, endLine = 3, maxChars = 60000)
        assertEquals("[行 2–3/共 5 行]\nbeta\ngamma", out)
    }

    @Test
    fun startLineOnlyReadsToEof() {
        val out = renderReadSlice(text, startLine = 4, endLine = null, maxChars = 60000)
        assertEquals("[行 4–5/共 5 行]\ndelta\nepsilon", out)
    }

    @Test
    fun capTruncatesAndAsksToNarrow() {
        val out = renderReadSlice(text, startLine = null, endLine = null, maxChars = 8)
        // 只给了 "alpha\nbe"：真实末行是第 2 行（beta 被切断），不能再号称 1–5
        assertEquals("[行 1–2/共 5 行，本次截断]\nalpha\nbe\n...(本次读到第 2 行；如需继续，请用相同 path 调用 read_file，并设置 startLine=3)", out)
    }

    @Test
    fun capTruncationReportsActualLastLineBelowTotal() {
        val out = renderReadSlice(text, startLine = null, endLine = null, maxChars = 8)
        val prefix = out.substringBefore('\n')
        assertTrue(prefix.contains("，本次截断"))
        val last = prefix.removePrefix("[行 ").substringAfter('–').substringBefore('/').toInt()
        assertTrue("末行号 $last 必须小于总行数 5，否则模型会误判已读全", last < 5)
    }

    @Test
    fun capTruncationOnSliceStartsFromFromLine() {
        // 从第 3 行起读，切在 "gamma" 中间：末行号 = from + 换行数 = 3
        val out = renderReadSlice(text, startLine = 3, endLine = null, maxChars = 5)
        assertEquals("[行 3–3/共 5 行，本次截断]\ngamma\n...(本次读到第 3 行；如需继续，请用相同 path 调用 read_file，并设置 startLine=4)", out)
    }

    @Test
    fun capCutExactlyOnLineBoundaryDoesNotOvercount() {
        // capped = "alpha\n" 恰好落在行边界：只含第 1 行，不能算成第 2 行
        val out = renderReadSlice(text, startLine = null, endLine = null, maxChars = 6)
        assertEquals("[行 1–1/共 5 行，本次截断]\nalpha\n\n...(本次读到第 1 行；如需继续，请用相同 path 调用 read_file，并设置 startLine=2)", out)
    }

    @Test
    fun capTruncationNeverExceedsRequestedEndLine() {
        // 请求 1–2 行但 cap 大于该段长度：不算截断，末行号仍是 2
        val out = renderReadSlice(text, startLine = 1, endLine = 2, maxChars = 60000)
        assertEquals("[行 1–2/共 5 行]\nalpha\nbeta", out)
        // 请求 1–2 行且 cap 切在该段中：末行号不得超过 2
        val cut = renderReadSlice(text, startLine = 1, endLine = 2, maxChars = 3).substringBefore('\n')
        assertEquals("[行 1–1/共 5 行，本次截断]", cut)
    }

    @Test
    fun rangeBeyondEofIsClampedToEnd() {
        val out = renderReadSlice(text, startLine = 4, endLine = 99, maxChars = 60000)
        assertEquals("[行 4–5/共 5 行]\ndelta\nepsilon", out)
    }

    @Test
    fun emptyRangeExplainsItself() {
        val out = renderReadSlice(text, startLine = 9, endLine = 12, maxChars = 60000)
        assertEquals("（空区间：文件共 5 行，请求第 9–12 行）", out)
        assertTrue(renderReadSlice(text, startLine = 3, endLine = 2, maxChars = 60000).startsWith("（空区间"))
    }

    @Test
    fun optionalIntArgParsesIntsOnly() {
        assertNull(optionalIntArg(buildJsonObject { }, "startLine"))
        assertEquals(3, optionalIntArg(buildJsonObject { put("startLine", 3) }, "startLine"))
        // 非整数（字符串/浮点字面量）一律按缺省处理，不抛异常
        assertNull(optionalIntArg(buildJsonObject { put("startLine", "abc") }, "startLine"))
        assertNull(optionalIntArg(buildJsonObject { put("startLine", 1.5) }, "startLine"))
    }

    @Test
    fun bigKotlinFileReturnsExplicitNextLineAtInlineLimit() {
        val big = buildString { repeat(800) { append("line $it of a rather long kotlin source file\n") } }
        assertTrue(big.length > 16_000)
        val first = renderReadSlice(big, startLine = null, endLine = null, maxChars = 16_000)
        assertTrue(first.startsWith("[行 1–"))
        assertTrue(first.contains("startLine="))
        val next = first.substringAfter("startLine=").substringBefore(')').toInt()
        val second = renderReadSlice(big, startLine = next, endLine = next + 800, maxChars = 16_000)
        assertTrue(second.startsWith("[行 $next–"))
    }

    @Test
    fun `character truncation provides exact continuation line`() {
        val text = (1..20).joinToString("\n") { "line-$it-abcdef" }
        val out = renderReadSlice(text, startLine = null, endLine = null, maxChars = 20)
        assertTrue(out.contains("本次读到第"))
        assertTrue(out.contains("startLine="))
        assertTrue(out.contains("共 20 行"))
    }
}
