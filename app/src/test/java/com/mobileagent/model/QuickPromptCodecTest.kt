package com.mobileagent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickPromptCodecTest {

    @Test
    fun `round trip preserves title and body`() {
        val list = listOf(
            QuickPrompt(title = "总结", body = "把上面的内容总结成三点"),
            QuickPrompt(title = "翻译", body = "翻译成英文")
        )
        val decoded = decodeQuickPrompts(encodeQuickPrompts(list))
        assertEquals(list, decoded)
    }

    @Test
    fun `empty list encodes to empty string`() {
        assertEquals("", encodeQuickPrompts(emptyList()))
        assertTrue(decodeQuickPrompts("").isEmpty())
        assertTrue(decodeQuickPrompts(null).isEmpty())
    }

    @Test
    fun `blank raw decodes to empty list`() {
        assertTrue(decodeQuickPrompts("   ").isEmpty())
    }

    @Test
    fun `broken json decodes to empty list instead of throwing`() {
        assertTrue(decodeQuickPrompts("{不是 JSON").isEmpty())
        assertTrue(decodeQuickPrompts("[{\"title\":\"a\"}]").isEmpty())
    }

    @Test
    fun `entries without body are dropped`() {
        val raw = encodeQuickPrompts(
            listOf(
                QuickPrompt(title = "有正文", body = "ok"),
                QuickPrompt(title = "空正文", body = "   ")
            )
        )
        val decoded = decodeQuickPrompts(raw)
        assertEquals(1, decoded.size)
        assertEquals("ok", decoded.single().body)
    }

    @Test
    fun `normalize drops unusable and duplicates`() {
        val normalized = normalizeQuickPrompts(
            listOf(
                QuickPrompt(title = "a", body = "同一句"),
                QuickPrompt(title = "b", body = "同一句 "),
                QuickPrompt(title = "c", body = ""),
                QuickPrompt(title = "d", body = "另一句")
            )
        )
        // 去重按 trim 后的 body 判断，所以「同一句」与「同一句 」算一条
        assertEquals(2, normalized.size)
        assertTrue(normalized.all { it.isUsable })
    }

    @Test
    fun `normalize keeps order of survivors`() {
        val normalized = normalizeQuickPrompts(
            listOf(
                QuickPrompt(title = "1", body = "one"),
                QuickPrompt(title = "2", body = ""),
                QuickPrompt(title = "3", body = "two")
            )
        )
        assertEquals(listOf("one", "two"), normalized.map { it.body })
    }

    @Test
    fun `unicode and newlines survive round trip`() {
        val list = listOf(QuickPrompt(title = "多行", body = "第一行\n第二行\t含制表符"))
        assertEquals(list, decodeQuickPrompts(encodeQuickPrompts(list)))
    }
}
