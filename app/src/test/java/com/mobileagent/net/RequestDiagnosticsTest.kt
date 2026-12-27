package com.mobileagent.net

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RequestDiagnosticsTest {
    @Test
    fun `snapshot records effective request semantics without prompt content`() {
        val request = ChatRequest(
            model = "deepseek-flash",
            messages = listOf(WireMessage(role = "user", content = JsonPrimitive("TOP SECRET PROMPT"))),
            reasoningEffort = "max",
            temperature = null,
            tools = listOf(WireTool(function = WireFunctionSpec("read_file", "read", kotlinx.serialization.json.buildJsonObject { }))),
            stream = true
        )
        val snapshot = request.sanitizedSnapshot()
        val rendered = snapshot.render()
        assertEquals("deepseek-flash", snapshot.model)
        assertEquals("max", snapshot.reasoningEffort)
        assertTrue(rendered.contains("stream=true"))
        assertTrue(rendered.contains("tool_names=read_file"))
        assertFalse(rendered.contains("TOP SECRET PROMPT"))
    }

    @Test
    fun `snapshot token estimate uses the same 2_5 chars per token caliber as request budget`() {
        // 1.23.111：与 RequestBudget.estimateInputTokensFromChars 同口径（2.5 字符/token）。
        val request = ChatRequest(
            model = "deepseek-flash",
            messages = listOf(WireMessage(role = "user", content = JsonPrimitive("x".repeat(250)))),
            stream = true
        )
        val snapshot = request.sanitizedSnapshot()
        assertEquals(250, snapshot.estimatedInputChars)
        assertEquals(100, snapshot.estimatedInputTokens)
    }

    @Test
    fun `snapshot image placeholder is 2560 chars so one image still counts as 1024 tokens`() {
        val imagePart = kotlinx.serialization.json.buildJsonObject {
            put("type", "image_url")
            put("image_url", kotlinx.serialization.json.buildJsonObject { put("url", "data:image/png;base64,AAAA") })
        }
        val content = kotlinx.serialization.json.buildJsonArray {
            add(kotlinx.serialization.json.buildJsonObject {
                put("type", "text")
                put("text", "hi")
            })
            add(imagePart)
        }
        val request = ChatRequest(
            model = "deepseek-flash",
            messages = listOf(WireMessage(role = "user", content = content)),
            stream = true
        )
        val snapshot = request.sanitizedSnapshot()
        assertEquals(2 + 2_560, snapshot.estimatedInputChars)
        assertEquals(1_025, snapshot.estimatedInputTokens)
    }
}
