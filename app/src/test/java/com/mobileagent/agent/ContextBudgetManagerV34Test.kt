package com.mobileagent.agent

import com.mobileagent.data.db.TokenStatDao
import com.mobileagent.model.AppSettings
import com.mobileagent.model.Attachment
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.ROLE_TOOL
import com.mobileagent.model.ROLE_USER
import com.mobileagent.model.STATUS_OK
import com.mobileagent.model.TokenStatEntity
import com.mobileagent.model.encodeAttachments
import com.mobileagent.net.ChatRequest
import com.mobileagent.net.ModelCapabilitiesCache
import com.mobileagent.net.ModelInfo
import com.mobileagent.net.NonStreamResponse
import com.mobileagent.net.OpenAiClient
import com.mobileagent.net.StreamEvent
import com.mobileagent.net.WireMessage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 1.23.34 动态上下文预算（任务书 3.3 / 测试场景 9–14）。
 * 预算解析走真实 [ContextBudgetManager.plan]（能力缓存 → 解析器 → 预算链），
 * 裁剪走真实 [trimHistoryByBudget]，超限走真实 [AgentRunner.run] 预检路径。
 */
class ContextBudgetManagerV34Test {

    @Before fun setUp() = ModelCapabilitiesCache.clear()
    @After fun tearDown() = ModelCapabilitiesCache.clear()

    private fun putFor(settings: AppSettings, vararg infos: ModelInfo) {
        val scope = ModelCapabilitiesCache.scope(settings.apiPath, settings.apiKey, settings.extraHeaders, settings.providerId)
        ModelCapabilitiesCache.put(settings.baseUrl, infos.toList(), scope = scope)
    }

    private fun settings(model: String) = AppSettings(
        baseUrl = "https://budget.example/v1",
        apiKey = "k",
        providerId = "openai",
        model = model
    )

    /** 场景 9：不同窗口模型得到不同预算——大窗口历史额度大，小窗口被钳到保守地板。 */
    @Test
    fun `different model windows produce different dynamic budgets`() {
        val wide = settings("wide-model")
        putFor(wide, ModelInfo(id = "wide-model", contextWindow = 200_000, maxOutputTokens = 32_000))
        val widePlan = ContextBudgetManager.plan(wide)
        assertEquals(200_000, widePlan.candidates.single().windowTokens)
        assertEquals(32_000, widePlan.candidates.single().outputReserveTokens)
        // 1.23.111 同口径换算（×5÷2）：(200000 − 32000) × 0.65 = 109200 → 273000
        // 输入总额度 (200000 − 32000) × 5 ÷ 2 = 420000
        assertEquals(273_000, widePlan.chain.historyChars)
        assertEquals(420_000, widePlan.chain.inputChars)

        val narrow = settings("narrow-model")
        putFor(narrow, ModelInfo(id = "narrow-model", contextWindow = 8_000, maxOutputTokens = 2_000))
        val narrowPlan = ContextBudgetManager.plan(narrow)
        assertEquals(2_000, narrowPlan.candidates.single().outputReserveTokens)
        // (8000 − 2000) × 0.65 = 3900 → 9750 字符，低于地板 → 抬到 min(24000, 15000) = 15000
        assertEquals(15_000, narrowPlan.chain.historyChars)
        // 6000 × 5 ÷ 2 = 15000
        assertEquals(15_000, narrowPlan.chain.inputChars)
        assertTrue(widePlan.chain.historyChars > narrowPlan.chain.historyChars)
    }

    /** 场景 10：输出预留 = min(max_output, effort 预留)，且绝不等于上下文窗口。 */
    @Test
    fun `output reserve is clamped by max output and separated from window`() {
        // o3 目录：窗口 200000、max_output 100000；默认 AUTO 档采用目录 defaultEffort=medium，
        // 预留 16384（低于四分之一窗口 50000 与 max_output 100000）。
        val plan = ContextBudgetManager.plan(settings("o3"))
        val candidate = plan.candidates.single()
        assertEquals(200_000, candidate.windowTokens)
        assertEquals(RequestBudget.MEDIUM_EFFORT_OUTPUT_RESERVE, candidate.outputReserveTokens)
        assertTrue(candidate.outputReserveTokens < candidate.windowTokens)

        // Provider 报很小的 max_output → 预留收紧到它，而不是沿用 65536。
        val s = settings("small-output")
        putFor(s, ModelInfo(id = "small-output", contextWindow = 128_000, maxOutputTokens = 4_096))
        val small = ContextBudgetManager.plan(s).candidates.single()
        assertEquals(4_096, small.outputReserveTokens)
        assertEquals(128_000, small.windowTokens)
    }

    /** 场景 11：系统提示词是固定开销——占用越大，工具输出剩余额度越小，且不为负。 */
    @Test
    fun `system prompt chars reduce tool output seed and never go negative`() {
        val s = settings("wide-model")
        putFor(s, ModelInfo(id = "wide-model", contextWindow = 200_000, maxOutputTokens = 32_000))
        val bare = ContextBudgetManager.plan(s)
        val withSystem = ContextBudgetManager.plan(s, systemPromptChars = 200_000)
        assertTrue(withSystem.toolOutputSeed.remainingChars < bare.toolOutputSeed.remainingChars)
        assertEquals(420_000 - 200_000, withSystem.toolOutputSeed.remainingChars)
        // 极端：系统段比整个输入额度还大 → 种子钳到 0，不出现负预算。
        val huge = ContextBudgetManager.plan(s, systemPromptChars = 900_000)
        assertEquals(0, huge.toolOutputSeed.remainingChars)
    }

    /** 场景 12：历史随预算动态调整——最新 user 消息永不丢，tool 配对不破坏。 */
    @Test
    fun `history trims to budget but keeps latest user message and tool pairing`() {
        fun msg(id: Long, role: String, chars: Int, calls: String? = null) = MessageEntity(
            id = id, sessionId = 1L, role = role, content = "x".repeat(chars),
            toolCallsJson = calls, toolCallId = if (role == ROLE_TOOL) "c1" else null,
            name = if (role == ROLE_TOOL) "big" else null, model = null,
            status = STATUS_OK, createdAt = id
        )
        val history = buildList {
            repeat(20) { add(msg(it + 1L, if (it % 2 == 0) ROLE_USER else ROLE_ASSISTANT, 2_000)) }
            add(msg(21L, ROLE_ASSISTANT, 10, calls = "[{\"id\":\"c1\"}]"))
            add(msg(22L, ROLE_TOOL, 5_000))
            add(msg(23L, ROLE_USER, 50))
        }
        // 小窗口预算（24000 地板）：40K+ 历史必须被裁，但尾部三条（含最新 user）保住。
        val small = trimHistoryByBudget(history, 24_000, MIN_RECENT_MESSAGES)
        assertTrue(small.size < history.size)
        assertEquals(23L, small.last().id)
        assertEquals(ROLE_USER, small.last().role)
        assertTrue("裁剪窗口不得以孤儿 tool 开头", small.first().role != ROLE_TOOL)
        // 大窗口预算：整段保留。
        assertEquals(history, trimHistoryByBudget(history, 273_000, MIN_RECENT_MESSAGES))
    }

    /** 场景 13：工具定义（schema）计入固定开销——声明越多，工具输出剩余额度越小。 */
    @Test
    fun `tool schema chars consume the shared input budget`() {
        val s = settings("wide-model")
        putFor(s, ModelInfo(id = "wide-model", contextWindow = 200_000, maxOutputTokens = 32_000))
        val bare = ContextBudgetManager.plan(s)
        val withSchemas = ContextBudgetManager.plan(s, toolSchemaChars = 250_000)
        assertEquals(420_000 - 250_000, withSchemas.toolOutputSeed.remainingChars)
        assertTrue(withSchemas.toolOutputSeed.remainingChars < bare.toolOutputSeed.remainingChars)
        // 已用历史同样逐字符扣减。
        val withHistory = ContextBudgetManager.plan(s, historyUsedChars = 100_000)
        assertEquals(bare.toolOutputSeed.remainingChars - 100_000, withHistory.toolOutputSeed.remainingChars)
    }

    /** 场景 14：多模态估算——base64 不当文本计价，按每张图固定预留；附件占位进历史预算。 */
    @Test
    fun `multimodal payloads are estimated as image tokens not base64 text`() {
        val bigBase64 = "A".repeat(2_000_000)
        val content = buildJsonArray {
            add(buildJsonObject { put("type", "text"); put("text", "看图") })
            add(buildJsonObject {
                put("type", "image_url")
                putJsonObject("image_url") { put("url", "data:image/png;base64,$bigBase64") }
            })
        }
        val request = ChatRequest(
            model = "m",
            messages = listOf(WireMessage(role = "user", content = content))
        )
        val estimate = RequestBudget.estimate(request, contextWindowTokens = 128_000)
        assertEquals(RequestBudget.IMAGE_TOKEN_ESTIMATE, estimate.estimatedImageTokens)
        assertTrue("base64 不得按文本计价：serialized=${estimate.serializedChars}", estimate.serializedChars < 10_000)
        assertFalse(estimate.exceeds)

        // 历史侧：图片附件按固定占位计入 wireCharCount。
        val plain = MessageEntity(
            id = 1, sessionId = 1L, role = ROLE_USER, content = "看图",
            toolCallsJson = null, toolCallId = null, name = null, model = null,
            status = STATUS_OK, createdAt = 1
        )
        val withImage = plain.copy(
            attachmentsJson = encodeAttachments(
                listOf(Attachment(path = "/tmp/pic.png", name = "pic.png", mime = "image/png", kind = Attachment.KIND_IMAGE))
            )
        )
        assertEquals(IMAGE_ATTACHMENT_ESTIMATE_CHARS, wireCharCount(withImage) - wireCharCount(plain))
    }

    /** 场景 9 续：主/备模型取最严格口径——切到小窗口备用模型不沿用主模型大预算。 */
    @Test
    fun `fallback model tightens the shared chain budget`() {
        val s = settings("wide-model").copy(fallbackModel = "narrow-model")
        putFor(
            s,
            ModelInfo(id = "wide-model", contextWindow = 200_000, maxOutputTokens = 32_000),
            ModelInfo(id = "narrow-model", contextWindow = 8_000, maxOutputTokens = 2_000)
        )
        val plan = ContextBudgetManager.plan(s)
        assertEquals(2, plan.candidates.size)
        assertEquals(15_000, plan.chain.historyChars)
        assertEquals(8_000, plan.chain.compressionWindowTokens)
        assertEquals(15_000, plan.chain.inputChars)
    }

    /** 未知窗口保守降级：不启用输入总额度护栏，explain 标注降级原因。 */
    @Test
    fun `unknown window degrades conservatively and is observable`() {
        val plan = ContextBudgetManager.plan(settings("my-private-model-v9"))
        assertTrue(plan.hasUnknownWindow)
        assertEquals(16_000, plan.chain.compressionWindowTokens)
        assertEquals(48_000, plan.chain.historyChars)
        assertEquals(0, plan.chain.inputChars)
        assertTrue(plan.explain().contains("degraded=unknown-window"))
        assertFalse("观测文本不得含 Key", plan.explain().contains("apiKey"))
    }

    // ---- 真实 AgentRunner 路径：小窗口 + 超长输入 → 可识别的预算不足错误 ----

    private class NoopTokenStatDao : TokenStatDao {
        override suspend fun since(since: Long): List<TokenStatEntity> = emptyList()
        override suspend fun all(): List<TokenStatEntity> = emptyList()
        override suspend fun page(limit: Int, offset: Int): List<TokenStatEntity> = emptyList()
        override suspend fun count(): Int = 0
        override suspend fun insert(stat: TokenStatEntity): Long = 1
        override suspend fun insertAll(items: List<TokenStatEntity>) = Unit
        override suspend fun deleteById(id: Long): Int = 0
        override suspend fun deleteSince(since: Long): Int = 0
        override suspend fun deleteByModel(model: String, since: Long): Int = 0
        override suspend fun deleteByProviderKey(key: String, since: Long): Int = 0
        override suspend fun before(before: Long): List<TokenStatEntity> = all().filter { it.createdAt < before }
        override suspend fun deleteBefore(before: Long): Int = 0
        override suspend fun clear() = Unit
    }

    private class NeverCalledClient : OpenAiClient(baseUrl = "http://localhost", apiKey = "k") {
        var called = false
        override fun stream(request: ChatRequest): Flow<StreamEvent> = flow { called = true }
        override fun chat(request: ChatRequest): NonStreamResponse {
            called = true
            throw UnsupportedOperationException()
        }
        override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse = chat(request)
    }

    @Test
    fun `real runner rejects oversized input with identifiable budget error`() = runTest {
        val s = settings("tiny-window-model")
        putFor(s, ModelInfo(id = "tiny-window-model", contextWindow = 2_000, maxOutputTokens = 500))
        val store = InMemoryChatStore()
        val client = NeverCalledClient()
        val runner = AgentRunner(
            store.sessionDao, store.messageDao, store.toolCallDao,
            ToolRegistry { emptyList() },
            NoopTokenStatDao(),
            clock = { 1_000L },
            clientFactory = { _, _, _, _ -> client }
        )
        val events = runner.run(1L, "x".repeat(100_000), s, personaPrompt = null).toList()
        val error = events.filterIsInstance<AgentEvent.Error>().single()
        assertTrue("错误必须可识别为预算不足：${error.message}", error.message.contains("超过模型输入预算"))
        assertTrue("错误里要给出窗口与预留，便于用户调整", error.message.contains("上下文 2000"))
        assertFalse("预检失败不得发起请求", client.called)
        // 最新 user 消息必须已落库保留（不因预算不足丢用户输入）。
        assertTrue(store.recordedMessages.any { it.role == ROLE_USER && it.content.length == 100_000 })
    }

    /** 场景 24（执行侧）：旧 Provider 无元数据的自定义模型照常完成真实运行。 */
    @Test
    fun `real runner completes with legacy model lacking metadata`() = runTest {
        val s = settings("legacy-custom-model")
        val store = InMemoryChatStore()
        val client = object : OpenAiClient(baseUrl = "http://localhost", apiKey = "k") {
            override fun stream(request: ChatRequest): Flow<StreamEvent> = flow {
                emit(StreamEvent.Completed("旧模型回答", emptyList(), finishReason = "stop"))
            }
            override fun chat(request: ChatRequest): NonStreamResponse = throw UnsupportedOperationException()
            override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse = chat(request)
        }
        val runner = AgentRunner(
            store.sessionDao, store.messageDao, store.toolCallDao,
            ToolRegistry { emptyList() },
            NoopTokenStatDao(),
            clock = { 1_000L },
            clientFactory = { _, _, _, _ -> client }
        )
        val events = runner.run(1L, "你好", s, personaPrompt = null).toList()
        assertTrue(events.any { it is AgentEvent.Finished })
        assertTrue(events.none { it is AgentEvent.Error })
    }
}