package com.mobileagent.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechTextTest {

    @Test
    fun stripsCodeFencesAndMarkers() {
        val markdown = """
            # 标题

            看这段代码：
            ```kotlin
            val x = 1
            ```

            **重点**：[链接](https://example.com)
        """.trimIndent()

        val text = speechText(markdown)

        assertFalse(text.contains("val x = 1"))
        assertTrue(text.contains("（代码略）"))
        assertTrue(text.contains("标题"))
        assertTrue(text.contains("重点"))
        assertTrue(text.contains("链接"))
        assertFalse(text.contains("**"))
        assertFalse(text.contains("https://"))
    }

    @Test
    fun capsLength() {
        assertEquals(10, speechText("x".repeat(100), maxChars = 10).length)
    }

    @Test
    fun appendsVoiceTextToInput() {
        assertEquals("你好", appendVoiceText("", "  你好  "))
        assertEquals("已有 你好", appendVoiceText("已有", "你好"))
        assertEquals("已有", appendVoiceText("已有", "   "))
    }
}
