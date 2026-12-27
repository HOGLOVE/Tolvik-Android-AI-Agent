package com.mobileagent.agent

import com.mobileagent.model.AppSettings
import com.mobileagent.model.ROLE_SYSTEM
import com.mobileagent.model.ROLE_USER
import com.mobileagent.model.STATUS_OK
import com.mobileagent.model.MessageEntity
import com.mobileagent.net.ChatRequest
import com.mobileagent.net.NonStreamChoice
import com.mobileagent.net.NonStreamResponse
import com.mobileagent.net.ApiHttpException
import com.mobileagent.net.OpenAiClient
import com.mobileagent.net.StreamEvent
import com.mobileagent.net.WireMessage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * [SummaryManager] 的**请求体契约**回归网。
 *
 * 只守一条不变式：压缩请求的 `messages[0].role` 必须是 `system`。
 * 部分上游对首条非 system 直接回 400 `code=11128`
 * 「first message is not system prompt」，而 [SummaryManager.compressContext] 的
 * `getOrElse` 会把异常吞成 null——表现为「压缩永远失败、历史只增不减」，
 * 长会话最终被顶爆，但日志里只有一行「上下文压缩失败」，看不出是请求体结构错了。
 *
 * 这条测试刻意断言的是**协议结构**而不是内容：只要首条不是 system，整条链路必死，
 * 与提示词写得好不好无关。
 */
class SummaryManagerRequestTest {

    /** 记录请求并回放固定摘要的假客户端。 */
    private class RecordingClient(private val reply: String) :
        OpenAiClient(baseUrl = "http://localhost", apiKey = "k") {

        var lastRequest: ChatRequest? = null
        var calls = 0

        override fun chat(request: ChatRequest): NonStreamResponse {
            calls++
            lastRequest = request
            return NonStreamResponse(
                choices = listOf(
                    NonStreamChoice(message = WireMessage(role = "assistant", content = JsonPrimitive(reply)))
                )
            )
        }

        override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse = chat(request)

        override fun stream(request: ChatRequest): Flow<StreamEvent> = flow {
            calls++
            lastRequest = request
            if (reply.isNotEmpty()) {
                emit(StreamEvent.Content(reply))
            }
            emit(StreamEvent.Completed(content = reply, toolCalls = emptyList(), finishReason = "stop"))
        }
    }

    private fun settings() = AppSettings(
        baseUrl = "https://api.openai.com/v1",
        apiKey = "test-key",
        model = "chat-model",
        compressModel = "cheap-model"
    )

    private fun message(id: Long, role: String, text: String) = MessageEntity(
        id = id,
        sessionId = 1L,
        role = role,
        content = text,
        toolCallsJson = null,
        toolCallId = null,
        name = null,
        model = null,
        status = STATUS_OK,
        createdAt = id
    )

    @Test
    fun `压缩请求首条消息必须是 system 否则上游回 400 code=11128`() = runBlocking {
        val client = RecordingClient("## 用户目标\n改构建脚本\n\n## 当前状态\n进行中")
        val manager = SummaryManager(
            clientFactory = { _, _, _, _ -> client }
        )

        manager.compressContext(
            settings = settings(),
            previousSummary = null,
            messages = listOf(
                message(1, ROLE_USER, "帮我改构建脚本"),
                message(2, "assistant", "好的")
            )
        )

        assertEquals("压缩是一次请求", 1, client.calls)
        val messages = client.lastRequest?.messages.orEmpty()
        assertEquals("必须是 system + user 两条", 2, messages.size)
        assertEquals(
            "首条必须是 system，否则整条压缩被上游 400 拒绝（历史只增不减的直接推手）",
            ROLE_SYSTEM,
            messages.first().role
        )
        assertEquals(
            "摘要格式要求与素材仍在 user 段，用户覆盖 sidecarPrompts[summary] 不受影响",
            ROLE_USER,
            messages.last().role
        )
    }

    @Test
    fun `strictHint 重试仍保持 system 首条`() = runBlocking {
        val client = RecordingClient("## 用户目标\n改构建脚本")
        val manager = SummaryManager(clientFactory = { _, _, _, _ -> client })

        manager.compressContext(
            settings = settings(),
            previousSummary = "旧摘要",
            messages = listOf(message(1, ROLE_USER, "继续")),
            strictHint = true
        )

        assertEquals(
            "重试路径与首轮同构，否则首次失败后重试也必然 400",
            ROLE_SYSTEM,
            client.lastRequest?.messages?.first()?.role
        )
    }

    @Test
    fun `空回复返回 null 而不抛出`() = runBlocking {
        val client = RecordingClient("")
        val manager = SummaryManager(clientFactory = { _, _, _, _ -> client })

        val result = manager.compressContext(
            settings = settings(),
            previousSummary = null,
            messages = listOf(message(1, ROLE_USER, "你好"))
        )

        assertNull("空摘要视为失败，由调用方跳过本轮压缩", result)
    }

    @Test
    fun `kimi-k3 等锁参模型省略 temperature 且 maxTokens 为 4096`() = runBlocking {
        val client = RecordingClient("## 用户目标\n修复压缩")
        val manager = SummaryManager(clientFactory = { _, _, _, _ -> client })

        manager.compressContext(
            settings = settings().copy(compressModel = "kimi-k3-preview"),
            previousSummary = null,
            messages = listOf(message(1, ROLE_USER, "测试"))
        )

        assertNull("锁参模型不得下发 temperature", client.lastRequest?.temperature)
        assertEquals(SummaryManager.MAX_SUMMARY_TOKENS, client.lastRequest?.maxTokens)
    }

    @Test
    fun `400 拒绝 temperature 时自动剥参重发并成功`() = runBlocking {
        val recorded = mutableListOf<ChatRequest>()
        val client = object : OpenAiClient(baseUrl = "http://localhost", apiKey = "k") {
            override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse {
                recorded += request
                if (request.temperature != null) {
                    throw ApiHttpException(400, null, message = "HTTP 400: invalid temperature")
                }
                return NonStreamResponse(
                    choices = listOf(
                        NonStreamChoice(message = WireMessage(role = "assistant", content = JsonPrimitive("ok-summary")))
                    )
                )
            }
        }
        val manager = SummaryManager(clientFactory = { _, _, _, _ -> client })
        val result = manager.compressContext(
            settings = settings(),
            previousSummary = null,
            messages = listOf(message(1, ROLE_USER, "测试"))
        )

        assertEquals("ok-summary", result)
        assertEquals(2, recorded.size)
        assertNull("第二次请求应已剥除 temperature", recorded[1].temperature)
    }

    @Test
    fun `非流式超时失败后重试自动切换流式保活成功`() = runBlocking {
        var streamCalled = false
        val client = object : OpenAiClient(baseUrl = "http://localhost", apiKey = "k") {
            override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse {
                throw IOException("AbortError: timeout")
            }

            override fun stream(request: ChatRequest): Flow<StreamEvent> = flow {
                streamCalled = true
                emit(StreamEvent.Content("streamed-summary"))
                emit(StreamEvent.Completed(content = "streamed-summary", toolCalls = emptyList(), finishReason = "stop"))
            }
        }
        val manager = SummaryManager(clientFactory = { _, _, _, _ -> client })
        val result = manager.compressContext(
            settings = settings().copy(compressModel = ""),
            previousSummary = null,
            messages = listOf(message(1, ROLE_USER, "测试"))
        )

        assertTrue("非流式传输错误重试应切换流式", streamCalled)
        assertEquals("streamed-summary", result)
    }

    @Test
    fun `独立摘要模型失败后降级使用主对话模型兜底`() = runBlocking {
        val triedModels = mutableListOf<String>()
        val manager = SummaryManager(
            clientFactory = { _, _, _, _ -> throw AssertionError("应走 settingsClientFactory") },
            settingsClientFactory = { _ ->
                object : OpenAiClient(baseUrl = "http://localhost", apiKey = "k") {
                    override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse {
                        triedModels += request.model
                        if (request.model == "cheap-model") throw IOException("model unavailable")
                        return NonStreamResponse(
                            choices = listOf(
                                NonStreamChoice(message = WireMessage(role = "assistant", content = JsonPrimitive("primary-ok")))
                            )
                        )
                    }

                    override fun stream(request: ChatRequest): Flow<StreamEvent> = flow {
                        triedModels += "${request.model}:stream"
                        throw IOException("stream unavailable")
                    }
                }
            }
        )
        val result = manager.compressContext(
            settings = settings(),
            previousSummary = null,
            messages = listOf(message(1, ROLE_USER, "测试"))
        )

        assertEquals("primary-ok", result)
        assertEquals(listOf("cheap-model", "cheap-model:stream", "chat-model"), triedModels)
    }

    @Test
    fun `非流式返回 JsonArray 文本块时跳过 thinking 块并提取 text 正文`() = runBlocking {
        val arrayContent = JsonArray(
            listOf(
                buildJsonObject {
                    put("type", "thinking")
                    put("text", "内部推理过程不应进入摘要")
                },
                buildJsonObject {
                    put("type", "text")
                    put("text", "## 用户目标\n修复上下文压缩")
                }
            )
        )
        val client = object : OpenAiClient(baseUrl = "http://localhost", apiKey = "k") {
            override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse =
                NonStreamResponse(
                    choices = listOf(
                        NonStreamChoice(message = WireMessage(role = "assistant", content = arrayContent))
                    )
                )
        }
        val manager = SummaryManager(clientFactory = { _, _, _, _ -> client })
        val outcome = manager.compressContextOutcome(
            settings = settings().copy(compressModel = ""),
            previousSummary = null,
            messages = listOf(message(1, ROLE_USER, "测试"))
        )

        assertEquals("## 用户目标\n修复上下文压缩", outcome.text)
        assertFalse(outcome.usedStream)
    }

    @Test
    fun `非流式因 length 空正文时重试自动切流式并扩容至 8192`() = runBlocking {
        val streamRequests = mutableListOf<ChatRequest>()
        val client = object : OpenAiClient(baseUrl = "http://localhost", apiKey = "k") {
            override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse =
                NonStreamResponse(
                    choices = listOf(
                        NonStreamChoice(
                            message = WireMessage(role = "assistant", content = JsonPrimitive(""), reasoningContent = "思考耗尽"),
                            finishReason = "length"
                        )
                    )
                )

            override fun stream(request: ChatRequest): Flow<StreamEvent> = flow {
                streamRequests += request
                emit(StreamEvent.Content("expanded-stream-summary"))
                emit(StreamEvent.Completed(content = "expanded-stream-summary", toolCalls = emptyList(), finishReason = "stop"))
            }
        }
        val manager = SummaryManager(clientFactory = { _, _, _, _ -> client })
        val outcome = manager.compressContextOutcome(
            settings = settings().copy(compressModel = ""),
            previousSummary = null,
            messages = listOf(message(1, ROLE_USER, "测试"))
        )

        assertEquals("expanded-stream-summary", outcome.text)
        assertTrue("空正文重试应切换流式", outcome.usedStream)
        assertEquals(SummaryManager.MAX_SUMMARY_TOKENS_RETRY, outcome.usedMaxTokens)
        assertEquals(1, streamRequests.size)
        assertEquals(SummaryManager.MAX_SUMMARY_TOKENS_RETRY, streamRequests.first().maxTokens)
    }

    @Test
    fun `401 鉴权失败直接跳过流式重试且禁止缩批`() = runBlocking {
        var streamCalls = 0
        val client = object : OpenAiClient(baseUrl = "http://localhost", apiKey = "k") {
            override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse {
                throw IOException("插件供应商失败: HTTP 401 Unauthorized")
            }

            override fun stream(request: ChatRequest): Flow<StreamEvent> = flow {
                streamCalls++
                throw IOException("should not retry stream on 401")
            }
        }
        val manager = SummaryManager(clientFactory = { _, _, _, _ -> client })
        val outcome = manager.compressContextOutcome(
            settings = settings().copy(compressModel = ""),
            previousSummary = null,
            messages = listOf(message(1, ROLE_USER, "测试"))
        )

        assertNull(outcome.text)
        assertEquals("401 不应对同模型切流式重试", 0, streamCalls)
        assertFalse("401 禁止触发缩批", outcome.allowShrinkRetry)
        assertTrue(outcome.diagnostic.orEmpty().contains("401"))
        assertTrue(outcome.diagnostic.orEmpty().contains("model=chat-model"))
    }

    @Test
    fun `独立摘要模型降级主模型成功时标记 usedPrimaryFallback 且 forcePrimaryModel 直连主模型`() = runBlocking {
        val triedModels = mutableListOf<String>()
        val manager = SummaryManager(
            clientFactory = { _, _, _, _ -> throw AssertionError("应走 settingsClientFactory") },
            settingsClientFactory = { _ ->
                object : OpenAiClient(baseUrl = "http://localhost", apiKey = "k") {
                    override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse {
                        triedModels += request.model
                        if (request.model == "cheap-model") {
                            throw ApiHttpException(401, null, message = "HTTP 401 invalid key")
                        }
                        return NonStreamResponse(
                            choices = listOf(
                                NonStreamChoice(message = WireMessage(role = "assistant", content = JsonPrimitive("primary-ok")))
                            )
                        )
                    }
                }
            }
        )
        val first = manager.compressContextOutcome(
            settings = settings(),
            previousSummary = null,
            messages = listOf(message(1, ROLE_USER, "测试"))
        )
        assertEquals("primary-ok", first.text)
        assertTrue("降级主模型成功应标记 usedPrimaryFallback", first.usedPrimaryFallback)
        assertEquals(listOf("cheap-model", "chat-model"), triedModels)

        triedModels.clear()
        val forced = manager.compressContextOutcome(
            settings = settings(),
            previousSummary = null,
            messages = listOf(message(1, ROLE_USER, "测试")),
            retryOnFailure = false,
            forcePrimaryModel = true
        )
        assertEquals("primary-ok", forced.text)
        assertEquals("forcePrimaryModel 应直接走主模型，不再打已失效的独立摘要模型", listOf("chat-model"), triedModels)
    }
}
