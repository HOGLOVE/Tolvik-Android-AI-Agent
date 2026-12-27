package com.mobileagent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 搬包后的兼容性：DataStore 按枚举名/枚举 id 存值，改名或改包不能丢数据。 */
class ModelLayerTest {

    @Test
    fun `ThemeMode 按名字反序列化`() {
        assertEquals(ThemeMode.DARK, ThemeMode.fromName("DARK"))
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromName("不存在的名字"))
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromName(null))
    }

    @Test
    fun `ThemeMode 名字是持久化契约`() {
        assertEquals(listOf("SYSTEM", "LIGHT", "DARK"), ThemeMode.entries.map { it.name })
    }

    @Test
    fun `AppLanguage 按 id 反序列化`() {
        assertEquals(AppLanguage.EN, AppLanguage.fromId("en"))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromId("fr"))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromId(null))
    }

    @Test
    fun `AppLanguage id 是持久化契约`() {
        assertEquals(listOf("system", "zh", "en"), AppLanguage.entries.map { it.id })
    }

    @Test
    fun `Verbosity 按名字反序列化`() {
        assertEquals(Verbosity.DETAILED, Verbosity.fromName("DETAILED"))
        assertEquals(Verbosity.NORMAL, Verbosity.fromName("乱写"))
        assertEquals(Verbosity.NORMAL, Verbosity.fromName(null))
    }

    @Test
    fun `外观滑块夹在区间内`() {
        assertEquals(0.6f, AppearanceLimits.clampBubbleOpacity(0.1f))
        assertEquals(1f, AppearanceLimits.clampBubbleOpacity(2f))
        assertEquals(1.3f, AppearanceLimits.clampChatFontScale(9f))
        assertEquals("100%", AppearanceLimits.percent(1f))
    }

    @Test
    fun `ToolResult 默认非错误且附件为空`() {
        val ok = ToolResult.ok("done")
        assertTrue(ok.text == "done")
        assertTrue(!ok.isError)
        assertTrue(ok.attachments.isEmpty())
        assertTrue(ToolResult.error("bad").isError)
    }
}
