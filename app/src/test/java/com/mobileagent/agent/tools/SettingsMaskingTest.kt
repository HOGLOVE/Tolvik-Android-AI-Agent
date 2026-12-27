package com.mobileagent.agent.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 设置读取的脱敏保证。
 *
 * 背景：`settings(action=get)` 会把结果写进对话历史并发往模型供应商。
 * 一旦这里回归，用户所有供应商的 API Key 都会离开设备——因此必须有断言钉住。
 */
class SettingsMaskingTest {

    @Test
    fun secretKeepsOnlyEdges() {
        assertEquals("sk-a****wxyz", SettingsMasking.secret("sk-abcdefghijwxyz"))
        assertEquals("短串全掩", "****", SettingsMasking.secret("short"))
        assertEquals("****", SettingsMasking.secret(""))
    }

    @Test
    fun headersMaskCredentialValues() {
        val text = "Authorization: Bearer sk-real-key\n" +
            "X-Api-Key: abc123\n" +
            "Cookie: sid=secret-session\n" +
            "Content-Type: application/json"
        val masked = SettingsMasking.headers(text)
        assertFalse("Authorization 的值必须消失", masked.contains("sk-real-key"))
        assertFalse("X-Api-Key 的值必须消失", masked.contains("abc123"))
        assertFalse("Cookie 的值必须消失", masked.contains("secret-session"))
        assertTrue("普通头保持原样", masked.contains("Content-Type: application/json"))
    }

    @Test
    fun providerSummaryOmitsKeys() {
        val text = SettingsMasking.providerSummary(listOf("kimi", "deepseek"))
        assertTrue(text.contains("2 个"))
        assertTrue(text.contains("kimi"))
        assertFalse("摘要不得包含任何 Key 形态", text.contains("sk-"))
        assertEquals("(无)", SettingsMasking.providerSummary(emptyList()))
    }
}
