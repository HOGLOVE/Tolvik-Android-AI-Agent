package com.mobileagent.agent.web

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R7 审查：分页切片的空结果边界。
 *
 * `max_chars` 允许到 1。若该位置正好是 emoji 的高位、而切片为了不拆代理对把
 * `end` 回退一位，就会返回空串：`has_more` 永远为真、`next_offset` 不前进，
 * 模型会卡在同一个 offset 上无限重试。
 */
class WebSliceBoundaryTest {

    @Test
    fun `maxChars 为 1 且切点落在代理对中间时必须返回完整码点`() {
        val text = "\uD83D\uDE00abc"
        val one = WebUrlSafety.slice(text, 0, 1)
        assertTrue("返回空串会让 next_offset 无法前进", one.isNotEmpty())
        assertFalse("不能只取到高位代理", Character.isHighSurrogate(one.last()))
        assertTrue("至少要包含一个完整码点", one == "\uD83D\uDE00")
    }

    @Test
    fun `maxChars 为 1 时 offset 前进一步后能继续读完剩余内容`() {
        val text = "\uD83D\uDE00abc"
        var offset = 0
        val out = StringBuilder()
        var guard = 0
        while (offset < text.length && guard++ < 10) {
            val piece = WebUrlSafety.slice(text, offset, 1)
            assertTrue("offset=$offset 返回空串，续读会死循环", piece.isNotEmpty())
            out.append(piece)
            offset += piece.length
        }
        assertTrue("续读应拼回原文", out.toString() == text)
    }

    @Test
    fun `全为代理对的正文在 maxChars 为 1 时逐码点返回`() {
        val text = "\uD83D\uDE00".repeat(3)
        var offset = 0
        var guard = 0
        while (offset < text.length && guard++ < 10) {
            val piece = WebUrlSafety.slice(text, offset, 1)
            assertTrue(piece.isNotEmpty())
            offset += piece.length
        }
        assertTrue("三轮内必须读完", guard <= 3)
    }
}
