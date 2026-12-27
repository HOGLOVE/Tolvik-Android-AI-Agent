package com.mobileagent.agent.sidecar

import com.mobileagent.model.AppSettings
import com.mobileagent.model.ROLE_SYSTEM
import com.mobileagent.model.ROLE_USER
import com.mobileagent.net.ChatRequest
import com.mobileagent.net.NonStreamChoice
import com.mobileagent.net.NonStreamResponse
import com.mobileagent.net.OpenAiClient
import com.mobileagent.net.WireMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 旁路组件的**请求体与失败语义**回归网：不发真请求，用假 [OpenAiClient] 截获 [ChatRequest]。
 *
 * 两条口径容易在这一层漏掉：
 * 1. 提示词覆盖是否真的走到了线上请求（`effectiveSidecarPrompts()` 接上但没被调用，
 *    单测里 `SidecarSettingsTest` 全绿、线上却仍是默认文案）；
 * 2. 失败语义：HTTP/解析类异常必须吞掉返回 null（旁路不能打断主对话），
 *    而 [CancellationException] 必须原样抛出（否则协程取消会被当成「标题生成失败」，
 *    调用方还会再补一次兜底，把已取消的活儿又干一遍）。
 */
class SidecarRequestTest {

    /** 记录请求并回放固定回复的假客户端。 */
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

        /** 截获请求里最后一条 user 消息的正文（旁路都是单条 user 消息）。 */
        fun lastUserPrompt(): String = lastRequest?.messages
            ?.lastOrNull { it.role == ROLE_USER }
            ?.content
            ?.let { (it as? JsonPrimitive)?.content }
            .orEmpty()
    }

    /** 按指定异常失败的假客户端。 */
    private class FailingClient(private val error: Throwable) :
        OpenAiClient(baseUrl = "http://localhost", apiKey = "k") {
        override fun chat(request: ChatRequest): NonStreamResponse = throw error
        override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse = chat(request)
    }

    private fun settings(overrides: Map<String, String> = emptyMap()) = AppSettings(
        model = "chat-model",
        sidecarPrompts = overrides
    )

    @Test
    fun `title sidecar 把覆盖文本发进请求且只请求一次`() = runBlocking {
        val client = RecordingClient("旁路提示词单测")
        val override = "只输出标题，不要解释"
        val sidecar = TitleSidecar(clientFor = { client })

        val title = sidecar.generate(
            modelSettings = settings(mapOf("title" to override)),
            userText = "首轮用户问题",
            assistantText = "首轮助手回答"
        )

        assertEquals("标题生成是一次请求，多打一次就是用户多付一次钱", 1, client.calls)
        val prompt = client.lastUserPrompt()
        assertTrue("覆盖文本必须真的进请求体：\n$prompt", prompt.contains(override))
        assertTrue("素材必须仍在请求体里", prompt.contains("首轮用户问题"))
        assertTrue(prompt.contains("首轮助手回答"))
        assertEquals("假 client 的回复经清洗后原样返回", "旁路提示词单测", title)
    }

    @Test
    fun `memory sidecar 把覆盖文本发进请求且只请求一次`() = runBlocking {
        val client = RecordingClient("fact | 用户偏好深色主题")
        val override = "只输出候选记忆行"
        val sidecar = MemorySidecar(clientFor = { client })

        val candidates = sidecar.extract(
            modelSettings = settings(mapOf("memory" to override)),
            transcript = "用户: 以后默认用深色主题",
            existingBlock = "【已有记忆】无"
        )

        assertEquals("抽取是一次请求", 1, client.calls)
        val prompt = client.lastUserPrompt()
        assertTrue("覆盖文本必须真的进请求体：\n$prompt", prompt.contains(override))
        assertTrue("既有记忆块要随请求送出，模型才能判重", prompt.contains("【已有记忆】无"))
        assertTrue("本次转录要随请求送出", prompt.contains("用户: 以后默认用深色主题"))
        assertEquals("换提示词不得改变解析口径", 1, candidates.size)
    }

    @Test
    fun `memory sidecar 首条消息必须是 system 否则上游回 400 code=11128`() = runBlocking {
        // 上游对 messages[0].role != "system" 直接回 400 code=11128
        // 「first message is not system prompt」，而旁路会把异常吞成空列表，
        // 表现为「记忆抽取一直静默失败、库永远不涨」。
        val client = RecordingClient("fact | 用户偏好深色主题")
        val sidecar = MemorySidecar(clientFor = { client })

        sidecar.extract(
            modelSettings = settings(),
            transcript = "用户: 以后默认用深色主题",
            existingBlock = "【已有记忆】无"
        )

        val messages = client.lastRequest?.messages.orEmpty()
        assertEquals("必须是 system + user 两条", 2, messages.size)
        assertEquals(
            "首条必须是 system，否则整条记忆抽取被上游 400 拒绝",
            ROLE_SYSTEM,
            messages.first().role
        )
        assertEquals("指令与素材仍在 user 段，用户覆盖不受影响", ROLE_USER, messages.last().role)
    }

    @Test
    fun `title sidecar 对运行时异常返回 null 而不抛出`() = runBlocking {
        val client = FailingClient(RuntimeException("上游 500"))

        val title = TitleSidecar(clientFor = { client })
            .generate(settings(), userText = "问题", assistantText = "回答")

        assertNull("旁路失败不能让主对话跟着炸，必须由调用方走兜底标题", title)
    }

    @Test
    fun `title sidecar 原样抛出取消异常`() = runBlocking {
        val cancelled = CancellationException("cancelled")
        val client = FailingClient(cancelled)

        val caught = runCatching {
            TitleSidecar(clientFor = { client })
                .generate(settings(), userText = "问题", assistantText = "回答")
        }.exceptionOrNull()

        assertTrue(
            "取消不是「生成失败」：被吞成 null 会让调用方继续补兜底，等于把已取消的活儿又干了一遍；实际为 $caught",
            caught is CancellationException
        )
        assertEquals("cancelled", caught?.message)
    }
}