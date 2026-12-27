package com.mobileagent.net

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnthropicMessageMapperTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `system prompts become top level system and OpenAI tools become Anthropic tools`() {
        val request = ChatRequest(
            model = "claude-sonnet-5-5",
            messages = listOf(
                WireMessage("system", JsonPrimitive("Act as an agent")),
                WireMessage("user", JsonPrimitive("Read a file"))
            ),
            tools = listOf(
                WireTool(
                    function = WireFunctionSpec(
                        name = "read_file",
                        description = "Read a file",
                        parameters = buildJsonObject { put("type", "object"); put("properties", JsonObject(emptyMap())) }
                    )
                )
            )
        )

        val body = AnthropicMessageMapper.requestBody(request, stream = true)
        val systemBlocks = body["system"] as JsonArray
        assertEquals("Act as an agent", systemBlocks.first().jsonObject["text"]!!.jsonPrimitive.content)
        assertEquals("ephemeral", systemBlocks.first().jsonObject["cache_control"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("claude-sonnet-5-5", body["model"]?.let { (it as JsonPrimitive).content })
        assertEquals(AnthropicMessageMapper.DEFAULT_MAX_TOKENS, (body["max_tokens"] as JsonPrimitive).content.toInt())
        assertEquals(true, (body["stream"] as JsonPrimitive).content.toBoolean())
        val tool = (body["tools"] as JsonArray).first().jsonObject
        assertEquals("read_file", (tool["name"] as JsonPrimitive).content)
        assertNotNull(tool["input_schema"])
        assertEquals("ephemeral", tool["cache_control"]!!.jsonObject["type"]!!.jsonPrimitive.content)
    }

    @Test
    fun `assistant tool calls and tool results map to native Anthropic blocks`() {
        val call = WireToolCall(
            id = "toolu_123",
            function = WireFunctionCall("read_file", "{\"path\":\"/tmp/a.txt\"}")
        )
        val request = ChatRequest(
            model = "claude-sonnet-5-5",
            messages = listOf(
                WireMessage("assistant", JsonPrimitive("Reading"), toolCalls = listOf(call)),
                WireMessage("tool", JsonPrimitive("hello"), toolCallId = "toolu_123")
            )
        )

        val body = AnthropicMessageMapper.requestBody(request, stream = false)
        val assistant = (body["messages"] as JsonArray)[0].jsonObject
        val assistantBlocks = (assistant["content"] as JsonArray)
        assertEquals("tool_use", (assistantBlocks[1].jsonObject["type"] as JsonPrimitive).content)
        assertEquals("/tmp/a.txt", assistantBlocks[1].jsonObject["input"]!!.jsonObject["path"]!!.jsonPrimitive.content)
        val result = (body["messages"] as JsonArray)[1].jsonObject
        val resultBlock = (result["content"] as JsonArray).first().jsonObject
        assertEquals("tool_result", (resultBlock["type"] as JsonPrimitive).content)
        assertEquals("toolu_123", (resultBlock["tool_use_id"] as JsonPrimitive).content)
    }

    @Test
    fun `signed thinking blocks are replayed byte for byte inside the same agent run`() {
        val call = WireToolCall("toolu_1", function = WireFunctionCall("x", "{}"))
        val assistantContent = JsonPrimitive("Working")
        val message = WireMessage("assistant", assistantContent, toolCalls = listOf(call))
        val key = AnthropicMessageMapper.assistantKey(assistantContent, listOf(call))
        val raw = buildJsonObject {
            put("type", "thinking")
            put("thinking", "")
            put("signature", "signed-opaque-value")
        }
        val body = AnthropicMessageMapper.requestBody(
            ChatRequest("claude-sonnet-5-5", listOf(message)),
            stream = true,
            rawAssistantBlocks = mapOf(key to listOf(raw))
        )
        val content = ((body["messages"] as JsonArray).first().jsonObject["content"] as JsonArray)
        assertEquals(raw, content.first().jsonObject)
        assertEquals("signed-opaque-value", content.first().jsonObject["signature"]!!.jsonPrimitive.content)
        assertFalse(content.first().jsonObject.containsKey("cache_control"))
    }

    @Test
    fun `trailing system context is merged into user message instead of top level system`() {
        val request = ChatRequest(
            model = "claude-sonnet-5-5",
            messages = listOf(
                WireMessage("system", JsonPrimitive("Static persona")),
                WireMessage("user", JsonPrimitive("Turn 1")),
                WireMessage("assistant", JsonPrimitive("Reply 1")),
                WireMessage("system", JsonPrimitive("Dynamic memory snippet")),
                WireMessage("user", JsonPrimitive("Turn 2"))
            )
        )
        val body = AnthropicMessageMapper.requestBody(request, stream = true)
        val systemBlocks = body["system"] as JsonArray
        assertEquals(1, systemBlocks.size)
        assertEquals("Static persona", systemBlocks.first().jsonObject["text"]!!.jsonPrimitive.content)

        val msgs = body["messages"] as JsonArray
        assertEquals(3, msgs.size)
        val turn2Blocks = msgs[2].jsonObject["content"] as JsonArray
        assertTrue(turn2Blocks.first().jsonObject["text"]!!.jsonPrimitive.content.contains("Dynamic memory snippet"))
        assertEquals("Turn 2", turn2Blocks[1].jsonObject["text"]!!.jsonPrimitive.content)
        // Breakpoint should land on stable history (Reply 1), before Turn 2 dynamic context.
        val reply1Blocks = msgs[1].jsonObject["content"] as JsonArray
        assertEquals("ephemeral", reply1Blocks.last().jsonObject["cache_control"]!!.jsonObject["type"]!!.jsonPrimitive.content)
    }

    @Test
    fun `breakpoint 4 advances across multi-round tool loops after turn 2 dynamic context`() {
        val call = WireToolCall("toolu_2", function = WireFunctionCall("read_file", "{\"path\":\"/tmp/b.txt\"}"))
        val request = ChatRequest(
            model = "claude-sonnet-5-5",
            messages = listOf(
                WireMessage("system", JsonPrimitive("Static persona")),
                WireMessage("user", JsonPrimitive("Turn 1")),
                WireMessage("assistant", JsonPrimitive("Reply 1")),
                WireMessage("system", JsonPrimitive("Dynamic memory snippet")),
                WireMessage("user", JsonPrimitive("Turn 2")),
                WireMessage("assistant", JsonPrimitive("Calling tool"), toolCalls = listOf(call)),
                WireMessage("tool", JsonPrimitive("file contents"), toolCallId = "toolu_2"),
                WireMessage("assistant", JsonPrimitive("Follow up"))
            )
        )
        val body = AnthropicMessageMapper.requestBody(request, stream = true)
        val msgs = body["messages"] as JsonArray
        // Turn 1 (0), Reply 1 (1), Dynamic+Turn 2 (2), Assistant tool_use (3), Tool result (4), Assistant (5)
        assertEquals(6, msgs.size)
        val reply1Blocks = msgs[1].jsonObject["content"] as JsonArray
        assertFalse(reply1Blocks.last().jsonObject.containsKey("cache_control"))
        val toolResultBlocks = msgs[4].jsonObject["content"] as JsonArray
        assertEquals("ephemeral", toolResultBlocks.last().jsonObject["cache_control"]!!.jsonObject["type"]!!.jsonPrimitive.content)
    }

    @Test
    fun `enableCacheControl false omits all cache_control markers`() {
        val request = ChatRequest(
            model = "claude-sonnet-5-5",
            messages = listOf(
                WireMessage("system", JsonPrimitive("Static persona")),
                WireMessage("user", JsonPrimitive("Turn 1"))
            ),
            tools = listOf(
                WireTool(
                    function = WireFunctionSpec(
                        name = "b_tool",
                        description = "B",
                        parameters = buildJsonObject { put("type", "object"); put("properties", JsonObject(emptyMap())) }
                    )
                ),
                WireTool(
                    function = WireFunctionSpec(
                        name = "a_tool",
                        description = "A",
                        parameters = buildJsonObject { put("type", "object"); put("properties", JsonObject(emptyMap())) }
                    )
                )
            )
        )
        val body = AnthropicMessageMapper.requestBody(request, stream = true, enableCacheControl = false)
        assertFalse(body.toString().contains("cache_control"))
        val tools = body["tools"] as JsonArray
        assertEquals("a_tool", tools[0].jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals("b_tool", tools[1].jsonObject["name"]!!.jsonPrimitive.content)
    }

    @Test
    fun `OpenAI base64 and URL image parts are converted to Anthropic image source`() {
        val dataUrl = "data:image/png;base64,aGVsbG8="
        val request = ChatRequest(
            model = "claude-sonnet-5-5",
            messages = listOf(
                WireMessage(
                    "user",
                    json.parseToJsonElement("""[{"type":"text","text":"Describe"},{"type":"image_url","image_url":{"url":"$dataUrl"}}]""")
                )
            )
        )
        val content = ((AnthropicMessageMapper.requestBody(request, false)["messages"] as JsonArray)
            .first().jsonObject["content"] as JsonArray)
        val image = content[1].jsonObject
        assertEquals("image", image["type"]?.jsonPrimitive?.content)
        assertEquals("base64", image["source"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals(dataUrl.substringAfter(','), image["source"]!!.jsonObject["data"]!!.jsonPrimitive.content)

        val remote = ChatRequest(
            "claude-sonnet-5-5",
            listOf(WireMessage("user", json.parseToJsonElement("""[{"type":"image_url","image_url":{"url":"https://example.com/a.png"}}]""")))
        )
        val remoteImage = (((AnthropicMessageMapper.requestBody(remote, false)["messages"] as JsonArray)
            .first().jsonObject["content"] as JsonArray).first().jsonObject)
        assertEquals("url", remoteImage["source"]!!.jsonObject["type"]!!.jsonPrimitive.content)
    }

    @Test
    fun `Claude Opus 5 point 5 keeps adaptive thinking enabled by default`() {
        val body = AnthropicMessageMapper.requestBody(
            ChatRequest("claude-opus-5-5", listOf(WireMessage("user", JsonPrimitive("hi")))), false
        )
        assertFalse(body.containsKey("thinking"))
    }

    @Test
    fun `native Anthropic requests never forward OpenAI temperature`() {
        val body = AnthropicMessageMapper.requestBody(
            ChatRequest(
                model = "claude-sonnet-5-5",
                messages = listOf(WireMessage("user", JsonPrimitive("hi"))),
                temperature = 0.0
            ),
            stream = false
        )
        assertFalse(body.containsKey("temperature"))
    }

    @Test
    fun `legacy Claude 4 point 5 uses a bounded manual thinking budget`() {
        val body = AnthropicMessageMapper.requestBody(
            ChatRequest(
                model = "claude-sonnet-4-5",
                messages = listOf(WireMessage("user", JsonPrimitive("hi"))),
                reasoningEffort = "high"
            ),
            stream = false
        )
        assertEquals("enabled", body["thinking"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals(6144, body["thinking"]!!.jsonObject["budget_tokens"]!!.jsonPrimitive.content.toInt())
        assertTrue(body["max_tokens"]!!.jsonPrimitive.content.toInt() > 6144)
    }

    @Test
    fun `Claude default thinking policy avoids unsupported disabled values`() {
        val sonnet55 = AnthropicMessageMapper.requestBody(
            ChatRequest("claude-sonnet-5-5", listOf(WireMessage("user", JsonPrimitive("hi")))), false
        )
        assertEquals("between_tools", sonnet55["thinking"]!!.jsonObject["type"]!!.jsonPrimitive.content)

        val opus55 = AnthropicMessageMapper.requestBody(
            ChatRequest("claude-opus-5-5", listOf(WireMessage("user", JsonPrimitive("hi")))), false
        )
        assertFalse(opus55["thinking"]?.jsonObject?.get("type")?.jsonPrimitive?.content == "disabled")

        val lowEffort = AnthropicMessageMapper.requestBody(
            ChatRequest("claude-opus-5-5", listOf(WireMessage("user", JsonPrimitive("hi"))), reasoningEffort = "low"), false
        )
        assertEquals("adaptive", lowEffort["thinking"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("low", lowEffort["output_config"]!!.jsonObject["effort"]!!.jsonPrimitive.content)
    }
}


class ProviderClientFactoryTest {
    @Test
    fun `official Anthropic host selects native Messages client`() {
        assertTrue(createProviderClient("https://api.anthropic.com/v1", "key", "", emptyMap()) is AnthropicClient)
    }

    @Test
    fun `Anthropic version header selects native client for a proxy`() {
        assertTrue(createProviderClient("https://proxy.example.test", "key", "", mapOf("anthropic-version" to "2026-10-21")) is AnthropicClient)
    }

    @Test
    fun `messages endpoint path selects native client for a custom proxy`() {
        assertTrue(createProviderClient("https://proxy.example.test", "key", "/anthropic/v1/messages", emptyMap()) is AnthropicClient)
    }

    @Test
    fun `OpenAI compatible provider remains on original client`() {
        assertTrue(createProviderClient("https://api.openai.com/v1", "key", "", emptyMap()) !is AnthropicClient)
    }
}
