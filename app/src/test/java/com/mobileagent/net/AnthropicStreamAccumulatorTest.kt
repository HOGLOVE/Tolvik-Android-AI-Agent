package com.mobileagent.net

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AnthropicStreamAccumulatorTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `thinking signature text tool input and usage are accumulated`() {
        val accumulator = AnthropicStreamAccumulator()
        accumulator.accept("message_start", """{"type":"message_start","message":{"usage":{"input_tokens":120,"cache_creation_input_tokens":12,"cache_read_input_tokens":35}}}""")
        accumulator.accept("content_block_start", """{"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":"","signature":""}}""")
        val thinkingEvents = accumulator.accept("content_block_delta", """{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"Planning"}}""")
        assertEquals("Planning", (thinkingEvents.single() as StreamEvent.Reasoning).text)
        accumulator.accept("content_block_delta", """{"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"signed"}}""")
        accumulator.accept("content_block_stop", """{"type":"content_block_stop","index":0}""")

        accumulator.accept("content_block_start", """{"type":"content_block_start","index":1,"content_block":{"type":"text","text":""}}""")
        val textEvents = accumulator.accept("content_block_delta", """{"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"Done"}}""")
        assertEquals("Done", (textEvents.single() as StreamEvent.Content).text)
        accumulator.accept("content_block_stop", """{"type":"content_block_stop","index":1}""")

        accumulator.accept("content_block_start", """{"type":"content_block_start","index":2,"content_block":{"type":"tool_use","id":"toolu_9","name":"read_file","input":{}}}""")
        accumulator.accept("content_block_delta", """{"type":"content_block_delta","index":2,"delta":{"type":"input_json_delta","partial_json":"{\"path\":\"/tmp/x\"}"}}""")
        accumulator.accept("content_block_stop", """{"type":"content_block_stop","index":2}""")
        accumulator.accept("message_delta", """{"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":42}}""")
        accumulator.accept("message_stop", """{"type":"message_stop"}""")

        val completed = accumulator.complete()
        assertEquals("Done", completed.content)
        assertEquals("tool_calls", completed.finishReason)
        assertEquals("read_file", completed.toolCalls.single().function.name)
        assertEquals("/tmp/x", json.parseToJsonElement(completed.toolCalls.single().function.arguments).jsonObject["path"]!!.jsonPrimitive.content)
        assertEquals(167, completed.usage.promptTokens)
        assertEquals(42, completed.usage.completionTokens)
        assertEquals(35, completed.usage.cachedTokens)
        assertEquals("signed", completed.rawContentBlocks.first()["signature"]!!.jsonPrimitive.content)
    }

    @Test
    fun `unknown events are ignored for forward compatibility`() {
        val accumulator = AnthropicStreamAccumulator()
        assertTrue(accumulator.accept("future_event_2027", """{"type":"future_event_2027","payload":{}}""").isEmpty())
        accumulator.accept("message_stop", """{"type":"message_stop"}""")
        assertTrue(accumulator.complete().toolCalls.isEmpty())
    }

    @Test(expected = java.io.IOException::class)
    fun `truncated streams without message stop fail`() {
        AnthropicStreamAccumulator().complete()
    }

    @Test(expected = java.io.IOException::class)
    fun `stream error events are surfaced`() {
        AnthropicStreamAccumulator().accept(
            "error",
            """{"type":"error","error":{"type":"overloaded_error","message":"Overloaded"}}"""
        )
    }

    @Test(expected = java.io.IOException::class)
    fun `malformed tool partial JSON fails rather than creating invalid call`() {
        val accumulator = AnthropicStreamAccumulator()
        accumulator.accept("content_block_start", """{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"id","name":"x","input":{}}}""")
        accumulator.accept("content_block_delta", """{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{bad"}}""")
        accumulator.accept("message_stop", """{"type":"message_stop"}""")
        accumulator.complete()
    }

    @Test
    fun `OpenAI风格的DONE哨兵被跳过而不是当成坏JSON`() {
        val accumulator = AnthropicStreamAccumulator()
        // 个别 Anthropic 兼容端点沿用 OpenAI 的流结束哨兵；官方协议不发
        assertTrue(accumulator.accept(null, "[DONE]").isEmpty())
        assertTrue(accumulator.accept("message_stop", " [DONE] \n").isEmpty())
    }

    @Test
    fun `真正的坏JSON仍然抛IOException`() {
        val accumulator = AnthropicStreamAccumulator()
        val error = runCatching { accumulator.accept("content_block_delta", "{not json") }.exceptionOrNull()
        assertTrue("应抛 IOException：$error", error is java.io.IOException)
    }
}
