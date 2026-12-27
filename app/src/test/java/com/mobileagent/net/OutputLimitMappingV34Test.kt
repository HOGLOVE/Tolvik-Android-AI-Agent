package com.mobileagent.net

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.23.34 最终预算闭环：验证 AgentRunner 计算的每轮输出上限
 * （ChatRequest.maxTokens）真正落到各适配器的请求体字段上。
 *
 * 链路：AgentRunner.roundOutputCap → ChatRequest.maxTokens →
 * OpenAI 兼容请求体 `max_tokens` / Anthropic 请求体 `max_tokens`。
 * 与 BudgetClosureFinalV34Test（上限取值来源）互补，本类只测字段映射。
 */
class OutputLimitMappingV34Test {

    // 与 OpenAiClient 默认 json 配置一致
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    private fun request(maxTokens: Int?): ChatRequest = ChatRequest(
        model = "closure-test-model",
        messages = listOf(WireMessage("user", JsonPrimitive("hi"))),
        maxTokens = maxTokens
    )

    @Test
    fun `OpenAI 兼容请求体携带 max_tokens 上限`() {
        val raw = json.encodeToString(ChatRequest.serializer(), request(1234))
        assertTrue(raw.contains("\"max_tokens\":1234"))
    }

    @Test
    fun `maxTokens 为 null 时 OpenAI 请求体省略 max_tokens 键`() {
        val raw = json.encodeToString(ChatRequest.serializer(), request(null))
        assertFalse(raw.contains("max_tokens"))
    }

    @Test
    fun `Anthropic 请求体透传 maxTokens 上限`() {
        val body = AnthropicMessageMapper.requestBody(
            request(1234).copy(model = "claude-3-haiku"),
            stream = true
        )
        assertEquals(1234, body["max_tokens"]!!.jsonPrimitive.content.toInt())
    }

    @Test
    fun `Anthropic maxTokens 为 null 时使用显式默认值而非无限`() {
        val body = AnthropicMessageMapper.requestBody(
            request(null).copy(model = "claude-3-haiku"),
            stream = false
        )
        assertEquals(
            AnthropicMessageMapper.DEFAULT_MAX_TOKENS,
            body["max_tokens"]!!.jsonPrimitive.content.toInt()
        )
    }
}