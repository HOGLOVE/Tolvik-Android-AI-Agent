package com.mobileagent.data.repo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class MemoryRepositoryTest {

    @Test
    fun `normalize strips all whitespace and case`() {
        // P2-11①：口径从「折叠为单空格」改为「删掉全部空白」，与 SQL 侧
        // 影子列 normalized 的唯一实现（P2-13② 后 SQL 侧不再有 replace 链），否则
        // 「A B」与「AB」会互相绕过 add 去重。
        assertEquals("helloworld", normalizeMemory("  Hello   WORLD "))
    }

    @Test
    fun `normalize strips newlines and tabs`() {
        assertEquals("abc", normalizeMemory("a\n\tb  c"))
    }

    @Test
    fun `normalize strips NBSP and ideographic space like SQL side`() {
        // SQL 侧 replace 链里有 char(160)（NBSP）与 char(12288)（U+3000），
        // Kotlin 侧必须同集合，否则「a<NBSP>b」在一边归一成 ab、另一边归一成 a<NBSP>b。
        assertEquals("ab", normalizeMemory("a\u00A0b"))
        assertEquals("ab", normalizeMemory("a\u3000b"))
    }

    @Test
    fun `same content with different spacing compares equal`() {
        assertEquals(normalizeMemory("用户喜欢简洁回答"), normalizeMemory(" 用户喜欢简洁回答  "))
    }

    @Test
    fun `different content compares unequal`() {
        assertNotEquals(normalizeMemory("a"), normalizeMemory("b"))
    }
}
