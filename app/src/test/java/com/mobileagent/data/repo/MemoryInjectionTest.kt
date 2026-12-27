package com.mobileagent.data.repo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 注入文本渲染（1.21.21）。
 *
 * 这个对象的价值在于「线上注入」与「设置页预览」共用同一份文本，所以断言只盯四件事：
 * 空输入不产生文本、边界声明在编号之前、编号连续且从 1 起、首尾说明在。
 */
class MemoryInjectionTest {

    @Test
    fun empty_input_renders_empty_string() {
        assertEquals("", MemoryInjection.render(emptyList()))
    }

    @Test
    fun renders_numbered_lines_in_given_order() {
        val text = MemoryInjection.render(listOf("喜欢简洁", "用中文", "在写 Tolvik"))
        val lines = text.lines()
        assertEquals(MemoryInjection.HEADER, lines.first())
        assertEquals(MemoryInjection.BOUNDARY_NOTE, lines[1])
        assertEquals("1. 喜欢简洁", lines[2])
        assertEquals("2. 用中文", lines[3])
        assertEquals("3. 在写 Tolvik", lines[4])
        assertEquals(MemoryInjection.FOOTER, lines.last())
    }

    @Test
    fun boundary_note_sits_before_numbered_entries() {
        // 声明要落在 HEADER 之后、第一条编号之前——位置错了模型读不到它
        val text = MemoryInjection.render(listOf("喜欢简洁", "用中文"))
        val noteAt = text.indexOf(MemoryInjection.BOUNDARY_NOTE)
        val firstEntryAt = text.indexOf("1. 喜欢简洁")
        assertTrue("声明应出现在注入文本里", noteAt >= 0)
        assertTrue("声明应在第一条编号之前", noteAt < firstEntryAt)
        assertTrue("声明应在 HEADER 之后", text.indexOf(MemoryInjection.HEADER) < noteAt)
        assertTrue("声明应在尾注之前", noteAt < text.indexOf(MemoryInjection.FOOTER))
    }

    @Test
    fun boundary_note_states_it_is_not_the_current_instruction() {
        // 防回归：这句是整段文本的核心约束，被删掉或被改成强祈使句都可能重演误判
        assertTrue(MemoryInjection.BOUNDARY_NOTE.contains("不是本轮"))
        assertTrue(MemoryInjection.render(listOf("只有一条")).contains(MemoryInjection.BOUNDARY_NOTE))
        assertFalse(MemoryInjection.BOUNDARY_NOTE.contains("必须"))
        assertFalse(MemoryInjection.BOUNDARY_NOTE.contains("禁止"))
    }

    @Test
    fun footer_mentions_numbered_citation() {
        // 编号只有在模型知道能引用时才有意义：尾注必须点名 [1]
        val text = MemoryInjection.render(listOf("只有一条"))
        assertTrue(text.contains("[1]"))
        assertTrue(text.endsWith(MemoryInjection.FOOTER))
    }

    @Test
    fun numbering_starts_at_one_and_stays_contiguous() {
        val numbered = MemoryInjection.numbered(listOf("a", "b", "c", "d"))
        assertEquals(listOf("1. a", "2. b", "3. c", "4. d"), numbered)
        assertFalse(numbered.any { it.startsWith("0.") })
    }

    @Test
    fun single_line_entry_keeps_no_dash_prefix() {
        // 旧格式是 "- xxx"，换成编号后不能残留破折号（模型会当成 Markdown 列表而不是编号锚点）
        val text = MemoryInjection.render(listOf("单条"))
        assertFalse(text.contains("\n- "))
    }
}
