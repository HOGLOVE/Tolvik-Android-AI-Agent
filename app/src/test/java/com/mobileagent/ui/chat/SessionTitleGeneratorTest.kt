package com.mobileagent.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionTitleGeneratorTest {

    @Test
    fun `removes title prefix quotes and explanation lines`() {
        assertEquals("Android 长期记忆优化", cleanGeneratedSessionTitle("标题：**Android 长期记忆优化**\n这是一个简短总结。"))
    }

    @Test
    fun `keeps only first non blank line`() {
        assertEquals("Fix provider routing", cleanGeneratedSessionTitle("\nFix provider routing\nMore details"))
    }

    @Test
    fun `rejects empty or one character title`() {
        assertNull(cleanGeneratedSessionTitle("\n  "))
        assertNull(cleanGeneratedSessionTitle("标题：A"))
    }

    @Test
    fun `limits title length`() {
        // 35 个无标点汉字，超出 32 上限 → 硬截断到 32 再补全角省略号
        val longTitle = "这是一个没有标点符号的长标题用来验证截断行为是否正确处理的样例文本内容"
        assertEquals(35, longTitle.length)
        val title = cleanGeneratedSessionTitle(longTitle)!!
        assertEquals(33, title.length)
        assertEquals(GENERATED_TITLE_MAX_CHARS + 1, title.length)
        assertTrue(title.endsWith("…"))
        assertEquals(longTitle.take(GENERATED_TITLE_MAX_CHARS), title.dropLast(1))
    }

    // --- ellipsizeTitle：统一断句 / 硬截断 ------------------------------------

    @Test
    fun `ellipsize appends ellipsis when no punctuation within range`() {
        val longTitle = "无标点内容".repeat(10) // 50 字，12..32 区间内没有任何标点
        val title = ellipsizeTitle(longTitle)
        assertEquals(GENERATED_TITLE_MAX_CHARS + 1, title.length)
        assertTrue(title.endsWith("…"))
        assertEquals(longTitle.take(GENERATED_TITLE_MAX_CHARS), title.dropLast(1))
    }

    @Test
    fun `ellipsize keeps punctuation break without ellipsis`() {
        val title = ellipsizeTitle("这个问题需要仔细排查一下，然后再决定如何修改代码并重新验证构建流程") // 33 字（超 32），标点在第 13 个字符
        assertEquals("这个问题需要仔细排查一下，", title)
        assertFalse(title.endsWith("…"))
    }

    @Test
    fun `ellipsize returns short title unchanged`() {
        assertEquals("帮我修构建脚本", ellipsizeTitle("帮我修构建脚本"))
        assertEquals("帮我修构建脚本", ellipsizeTitle("  帮我修构建脚本  "))
        assertEquals("Fix provider routing", ellipsizeTitle("Fix provider routing"))
    }

    @Test
    fun `ellipsize keeps 31 char title unchanged without ellipsis`() {
        val title31 = "无标点内容".repeat(6) + "啊" // 12..32 断句区间内无标点，但总长 31 ≤ 32
        assertEquals(31, title31.length)
        assertEquals(title31, ellipsizeTitle(title31))
        assertEquals(title31, cleanGeneratedSessionTitle(title31))
        assertFalse(ellipsizeTitle(title31).endsWith("…"))
    }

    @Test
    fun `ellipsize truncates 40 char title to 33 with fullwidth ellipsis`() {
        val title40 = "无标点内容".repeat(8) // 40 个无标点汉字
        assertEquals(40, title40.length)
        val title = ellipsizeTitle(title40)
        assertEquals(33, title.length)
        assertEquals(title40.take(32), title.dropLast(1))
        assertTrue(title.endsWith("…"))
        // 清洗与兜底两条路径上限必须一致
        assertEquals(title, cleanGeneratedSessionTitle(title40))
        assertEquals(title, fallbackSessionTitle(title40))
    }

    @Test
    fun `ellipsize honors explicit max`() {
        val longTitle = "无标点内容".repeat(6)
        assertEquals(longTitle.take(10) + "…", ellipsizeTitle(longTitle, max = 10))
    }

    @Test
    fun `cleanGeneratedSessionTitle ellipsizes runaway title`() {
        val title = cleanGeneratedSessionTitle("会话标题：" + "无标点内容".repeat(8))!! // 40 字
        assertEquals(GENERATED_TITLE_MAX_CHARS + 1, title.length)
        assertTrue(title.endsWith("…"))
    }

    // --- fallbackSessionTitle：本地兜底标题 -----------------------------------

    @Test
    fun `strips list number prefix`() {
        assertEquals("帮我修构建脚本", fallbackSessionTitle("1. 帮我修构建脚本"))
    }

    @Test
    fun `skips date line and uses next line`() {
        assertEquals(
            "帮我排查深色模式闪屏",
            fallbackSessionTitle("2024-05-01 记录了问题\n帮我排查深色模式闪屏")
        )
    }

    @Test
    fun `returns null for digits and punctuation only`() {
        assertNull(fallbackSessionTitle("12345\n!!!\n()"))
    }

    @Test
    fun `skips markdown headings and fenced code`() {
        val text = "# 会话标题\n```kotlin\nval x = 1\n```\n帮我把日志级别改成 debug"
        assertEquals("帮我把日志级别改成 debug", fallbackSessionTitle(text))
    }

    @Test
    fun `breaks long title at punctuation within limit`() {
        val title = fallbackSessionTitle("这个问题需要仔细排查一下，然后再决定如何修改代码并重新验证构建流程")
        assertEquals("这个问题需要仔细排查一下", title)
        assertTrue(title!!.length <= 32)
    }

    @Test
    fun `strips inline bold and code markers`() {
        assertEquals("请修复深色模式的闪屏问题", fallbackSessionTitle("请修复**深色**模式的`闪屏`问题"))
    }

    @Test
    fun `returns null when only list markers`() {
        assertNull(fallbackSessionTitle("1.\n2、\n①\n- 第一项\nA. \n"))
    }

    @Test
    fun `keeps short chinese first sentence intact`() {
        assertEquals("帮我把会话自动命名改成异步执行", fallbackSessionTitle("帮我把会话自动命名改成异步执行"))
    }
}