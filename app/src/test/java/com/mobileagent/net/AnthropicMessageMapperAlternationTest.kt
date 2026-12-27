package com.mobileagent.net

import com.mobileagent.model.ROLE_SYSTEM
import com.mobileagent.model.ROLE_USER
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

class AnthropicMessageMapperAlternationTest {

    private fun sampleRequest(): ChatRequest = ChatRequest(
        model = "claude-sonnet-4-5",
        messages = listOf(
            WireMessage(role = ROLE_USER, content = JsonPrimitive("排查日志")),
            WireMessage(role = ROLE_SYSTEM, content = JsonPrimitive("【任务进度】进行中"))
        )
    )

    @Test
    fun `默认保持末尾上下文独立成条以保护 user_1 前缀缓存`() {
        val body = AnthropicMessageMapper.requestBody(
            request = sampleRequest(),
            stream = false,
            enableCacheControl = false
        )
        val messages = body["messages"]!!.jsonArray
        assertEquals(2, messages.size)
        assertEquals("user", messages[0].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals("user", messages[1].jsonObject["role"]!!.jsonPrimitive.content)
    }

    @Test
    fun `开启 mergeTrailingContextIntoUser 后合并为单条 user 消息以兼容严格中转`() {
        val body = AnthropicMessageMapper.requestBody(
            request = sampleRequest(),
            stream = false,
            enableCacheControl = false,
            mergeTrailingContextIntoUser = true
        )
        val messages = body["messages"]!!.jsonArray
        assertEquals(1, messages.size)
        assertEquals("user", messages[0].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals(2, messages[0].jsonObject["content"]!!.jsonArray.size)
    }
}
