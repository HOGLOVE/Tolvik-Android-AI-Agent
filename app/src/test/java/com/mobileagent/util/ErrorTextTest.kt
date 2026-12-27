package com.mobileagent.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * 400 文案要能区分「上下文过长」与「参数不被支持」，靠的是附带服务端 message；
 * 同时原文可能回显密钥，必须打码后才能进界面。
 */
class ErrorTextTest {

    private fun humanize(raw: String) = humanizeError(IOException(raw))

    @Test
    fun `400 附带服务端 message 原文`() {
        val text = humanize(
            """HTTP 400: {"error":{"message":"Invalid request: temperature is not supported for this model","type":"invalid_request_error"}}"""
        )
        assertTrue(text.contains("（400）"))
        assertTrue(
            text.contains("服务端原文：Invalid request: temperature is not supported for this model")
        )
    }

    @Test
    fun `400 无 message 字段时只给泛化文案`() {
        val text = humanize("""HTTP 400: {"error":{"type":"invalid_request_error"}}""")
        assertTrue(text.contains("请求被服务端拒绝（400）"))
        assertFalse(text.contains("服务端原文："))
    }

    @Test
    fun `400 原文里的 Key 必须打码`() {
        val text = humanize(
            """HTTP 400: {"error":{"message":"Incorrect API key provided: sk-abc123def456ghi789"}}"""
        )
        assertFalse(text.contains("sk-abc123def456ghi789"))
        assertTrue(text.contains("***"))
    }

    @Test
    fun `400 长原文截断到 120 字`() {
        val long = "x".repeat(200)
        val text = humanize("""HTTP 400: {"error":{"message":"$long"}}""")
        val detail = text.substringAfter("服务端原文：")
        assertEquals(121, detail.length) // 120 字 + 省略号
        assertTrue(detail.endsWith("…"))
    }

    @Test
    fun `400 原文里的换行被压成单行`() {
        val text = humanize("""HTTP 400: {"error":{"message":"line one\nline two"}}""")
        assertTrue(text.contains("line one line two"))
        assertFalse(text.contains("line one\nline two"))
    }

    @Test
    fun `非 400 不附带原文`() {
        val text = humanize("""HTTP 429: {"error":{"message":"rate limit exceeded"}}""")
        assertTrue(text.contains("（429）"))
        assertFalse(text.contains("rate limit exceeded"))
    }

    @Test
    fun `401 文案保持原样`() {
        assertEquals(
            "鉴权失败（401）：API Key 无效或没有该模型权限。请到 设置 → 模型 检查 Key 与授权。",
            humanize("""HTTP 401: {"error":{"message":"invalid api key"}}""")
        )
    }

    @Test
    fun `插件错误砍掉 JSON 尾巴时保留脱敏后的 msg 摘要`() {
        val text = humanize(
            """Error: 上游流式 HTTP 429: {"error":{"data":{"code":14018,"msg":"额度已用尽，请购买加量包","token":"sk-secret123456"}}}"""
        )
        assertTrue(text.startsWith("Error: 上游流式 HTTP 429：额度已用尽，请购买加量包"))
        assertFalse(text.contains("sk-secret123456"))
        assertFalse(text.contains("{"))
    }

    @Test
    fun `插件错误 JSON 无 message 字段时仍安全截断`() {
        val text = humanize("""Error: 上游流式 HTTP 502: {"raw":"internal stack"}""")
        assertEquals("Error: 上游流式 HTTP 502", text)
    }
}
