package com.mobileagent.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QuotedReplyTest {

    @Test
    fun nullIdYieldsNoPrefix() {
        assertNull(buildQuotedPrefix(null, "user", "帮我看下这段报错"))
    }

    @Test
    fun zeroIdYieldsNoPrefix() {
        assertNull(buildQuotedPrefix(0, "user", "帮我看下这段报错"))
    }

    @Test
    fun blankSummaryYieldsNoPrefix() {
        assertNull(buildQuotedPrefix(42, "user", "   \n  "))
    }

    @Test
    fun prefixCarriesIdRoleAndSummary() {
        val prefix = buildQuotedPrefix(42, "user", "帮我看下这段报错")
        assertEquals("[引用 #42 · user] 帮我看下这段报错\n\n", prefix)
    }

    @Test
    fun blankRoleFallsBackToQuestionMark() {
        val prefix = buildQuotedPrefix(7, "  ", "摘要")
        assertEquals("[引用 #7 · ?] 摘要\n\n", prefix)
    }

    @Test
    fun multilineSummaryCollapsedToSingleLine() {
        val summary = normalizeQuotedSummary("第一行\n第二行\r\n  第三行")
        assertEquals("第一行 第二行 第三行", summary)
    }

    @Test
    fun consecutiveWhitespaceCollapsed() {
        assertEquals("a b c", normalizeQuotedSummary("a    b\t\tc"))
    }

    @Test
    fun longSummaryTruncatedWithEllipsisWithinLimit() {
        val raw = "x".repeat(200)
        val summary = normalizeQuotedSummary(raw, maxChars = 80)
        assertEquals(80, summary.length)
        assertTrue(summary.endsWith("…"))
        assertEquals(79, summary.dropLast(1).length)
    }

    @Test
    fun truncationTrimsTrailingSpaceBeforeEllipsis() {
        // 第 79 个字符是空格时，不能留下「文字 …」，省略号要紧贴最后一个非空字符。
        // 约定是「不超过 maxChars」而非「必须等于 maxChars」，所以此处trim掉空格后总数是 79。
        // 输入的第 79 个字符是空格，归一化阶段就被折叠/trim 掉了，
        // 所以最终是 78 个 'a' + 省略号 = 79；断言按「不超过 maxChars」的约定写。
        val raw = "a".repeat(78) + " " + "b".repeat(50)
        val summary = normalizeQuotedSummary(raw, maxChars = 80)
        assertTrue("长度应 <= maxChars，实际 ${summary.length}", summary.length <= 80)
        assertTrue(summary.endsWith("…"))
        assertTrue("省略号前不应有空白", summary.dropLast(1).endsWith("a"))
        assertEquals(79, summary.length)
    }

    @Test
    fun shortSummaryUntouched() {
        assertEquals("短摘要", normalizeQuotedSummary("短摘要"))
    }

    @Test
    fun prependKeepsTextWhenNoPrefix() {
        assertEquals("正文", prependQuotedPrefix("正文", null))
        assertEquals("正文", prependQuotedPrefix("正文", ""))
    }

    @Test
    fun prependPutsPrefixFirst() {
        assertEquals("[引用 #1 · user] 摘要\n\n正文", prependQuotedPrefix("正文", "[引用 #1 · user] 摘要\n\n"))
    }
}
