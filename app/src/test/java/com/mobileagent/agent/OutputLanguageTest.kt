package com.mobileagent.agent

import com.mobileagent.model.AppLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OutputLanguageTest {

    @Test
    fun `zh always asks for chinese`() {
        val text = OutputLanguage.instruction(AppLanguage.ZH, "en-US")
        assertEquals(OutputLanguage.CHINESE, text)
        assertTrue(text.contains("简体中文"))
    }

    @Test
    fun `en always asks for english`() {
        val text = OutputLanguage.instruction(AppLanguage.EN, "zh-CN")
        assertEquals(OutputLanguage.ENGLISH, text)
    }

    @Test
    fun `system follows chinese locale`() {
        assertEquals(
            OutputLanguage.CHINESE,
            OutputLanguage.instruction(AppLanguage.SYSTEM, "zh-Hans-CN")
        )
    }

    @Test
    fun `system follows english locale`() {
        // 跟随时不能硬落中文：英文系统用户会看到中文正文
        assertEquals(
            OutputLanguage.ENGLISH,
            OutputLanguage.instruction(AppLanguage.SYSTEM, "en-GB")
        )
    }

    @Test
    fun `system with unknown locale falls back to english`() {
        assertEquals(OutputLanguage.ENGLISH, OutputLanguage.instruction(AppLanguage.SYSTEM, "fr-FR"))
        assertEquals(OutputLanguage.ENGLISH, OutputLanguage.instruction(AppLanguage.SYSTEM, ""))
    }

    @Test
    fun `isChineseTag is case and separator insensitive`() {
        listOf("zh", "ZH", "zh-CN", "zh_CN", "zh-Hans-CN", " zH-TW ").forEach {
            assertTrue("$it 应判为中文", OutputLanguage.isChineseTag(it))
        }
        listOf("en", "en-US", "zhx", "z", "", "chinese").forEach {
            assertFalse("$it 不应判为中文", OutputLanguage.isChineseTag(it))
        }
    }

    @Test
    fun `both instructions constrain reasoning and keep code verbatim`() {
        // 思考段语言才是本条需求的主诉：只约束正文时模型会切英文思考
        listOf(OutputLanguage.CHINESE, OutputLanguage.ENGLISH).forEach { text ->
            assertTrue(text.contains("reasoning"))
            assertTrue(text.contains("保持原文") || text.contains("verbatim"))
        }
    }
}
