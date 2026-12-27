package com.mobileagent.agent

import com.mobileagent.model.Attachment
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.ROLE_TOOL
import com.mobileagent.model.ROLE_USER
import com.mobileagent.net.AnthropicMessageMapper
import com.mobileagent.net.ChatRequest
import com.mobileagent.net.WireFunctionCall
import com.mobileagent.net.WireFunctionSpec
import com.mobileagent.net.WireMessage
import com.mobileagent.net.WireTool
import com.mobileagent.net.WireToolCall
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 跨协议缓存与预算契约测试：
 * 1. 大 base64 图片在 historyItemChars 与 wireItemCharCount 中均不得按原文计入预算；
 * 2. 工具列表在乱序输入下，Anthropic 序列化结果保持确定性顺序；
 * 3. insertAnchorAtTail = true 时，OpenAI 风格 messages 与 Anthropic requestBody
 *    在第 1→2 轮之间都保持 [system, ..., user_1] 前缀不变（不改写 user_1 content）。
 */
class CrossProtocolCacheContractTest {

    @Test
    fun `多模态 base64 图片在预算估算中只计占位 token 而不计原文长度`() {
        val hugeBase64 = "A".repeat(200_000)
        val content = buildJsonArray {
            add(buildJsonObject {
                put("type", "text")
                put("text", "看图")
            })
            add(buildJsonObject {
                put("type", "image_url")
                put("image_url", buildJsonObject {
                    put("url", "data:image/jpeg;base64,$hugeBase64")
                })
            })
        }
        val item = HistoryItem(
            wire = WireMessage(role = ROLE_USER, content = content),
            images = listOf(
                Attachment(
                    path = "/tmp/shot.jpg",
                    name = "shot.jpg",
                    mime = "image/jpeg",
                    kind = Attachment.KIND_IMAGE
                )
            )
        )

        val expected = 2 + IMAGE_ATTACHMENT_ESTIMATE_CHARS
        assertEquals(expected, historyItemChars(item))
        assertEquals(expected, wireItemCharCount(item))
    }

    @Test
    fun `Anthropic 序列化对乱序工具列表保持确定性顺序`() {
        val toolZ = WireTool(
            function = WireFunctionSpec("zeta", "z", buildJsonObject { put("type", "object") })
        )
        val toolA = WireTool(
            function = WireFunctionSpec("alpha", "a", buildJsonObject { put("type", "object") })
        )
        val toolM = WireTool(
            function = WireFunctionSpec("mid", "m", buildJsonObject { put("type", "object") })
        )

        fun toolNames(tools: List<WireTool>): List<String> {
            val req = ChatRequest(
                model = "claude-sonnet-4-5",
                messages = listOf(WireMessage(role = ROLE_USER, content = JsonPrimitive("hi"))),
                tools = tools
            )
            val body = AnthropicMessageMapper.requestBody(req, stream = false)
            return body["tools"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
        }

        val order1 = toolNames(listOf(toolZ, toolA, toolM))
        val order2 = toolNames(listOf(toolM, toolZ, toolA))
        assertEquals(listOf("alpha", "mid", "zeta"), order1)
        assertEquals(order1, order2)
    }

    @Test
    fun `尾部锚点在第 1 到第 2 轮间保护 user_1 前缀且不改写 Anthropic user_1 内容`() = runBlocking {
        val builder = PromptBuilder()
        val userItem = HistoryItem(wire = WireMessage(role = ROLE_USER, content = JsonPrimitive("帮我排查日志")))
        val assistantCall = HistoryItem(
            wire = WireMessage(
                role = ROLE_ASSISTANT,
                content = JsonPrimitive(""),
                toolCalls = listOf(
                    WireToolCall(
                        id = "call_1",
                        function = WireFunctionCall("read_file", """{"path":"a.log"}""")
                    )
                )
            )
        )
        val toolResult = HistoryItem(
            wire = WireMessage(
                role = ROLE_TOOL,
                toolCallId = "call_1",
                content = JsonPrimitive("ERROR line 42")
            )
        )

        val r1Messages = builder.buildMessages(
            history = listOf(userItem),
            personaPrompt = "你是助手",
            searchEnabled = false,
            memories = listOf("喜欢简洁"),
            visionEnabled = false,
            contextSummary = null,
            userText = "帮我排查日志",
            taskAnchorText = """【任务进度】
进行中：排查""",
            skillRelevantText = "技能指引",
            insertAnchorAtTail = true
        )
        val r2Messages = builder.buildMessages(
            history = listOf(userItem, assistantCall, toolResult),
            personaPrompt = "你是助手",
            searchEnabled = false,
            memories = listOf("喜欢简洁"),
            visionEnabled = false,
            contextSummary = null,
            userText = "帮我排查日志",
            taskAnchorText = """【任务进度】
已完成：读日志""",
            skillRelevantText = "技能指引",
            insertAnchorAtTail = true
        )

        val r1UserIdx = r1Messages.indexOfFirst { it.role == ROLE_USER }
        assertTrue(r1UserIdx >= 0)
        // OpenAI 风格：从消息 0 到 user_1 的整段前缀逐条一致
        assertEquals(r1Messages.subList(0, r1UserIdx + 1), r2Messages.subList(0, r1UserIdx + 1))

        // Anthropic 协议：user_1 自身的 content 块在两轮间逐字一致（不会被混入锚点再抽走）
        // 断点 cache_control 会随消息数量从 r1 的 user_1(0) 移到 r2 的 tool_1(2)，
        // 因此这里关闭 cache_control 来纯粹验证 user_1 的 content 块未被锚点改写。
        val r1Anthropic = AnthropicMessageMapper.requestBody(
            ChatRequest(model = "claude-sonnet-4-5", messages = r1Messages),
            stream = false,
            enableCacheControl = false
        )
        val r2Anthropic = AnthropicMessageMapper.requestBody(
            ChatRequest(model = "claude-sonnet-4-5", messages = r2Messages),
            stream = false,
            enableCacheControl = false
        )
        assertEquals(r1Anthropic["system"], r2Anthropic["system"])
        val r1UserMsg = r1Anthropic["messages"]!!.jsonArray[0].jsonObject
        val r2UserMsg = r2Anthropic["messages"]!!.jsonArray[0].jsonObject
        assertEquals(r1UserMsg, r2UserMsg)
    }
}
