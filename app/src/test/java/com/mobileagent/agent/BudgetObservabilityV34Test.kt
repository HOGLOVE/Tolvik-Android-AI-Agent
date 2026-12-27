package com.mobileagent.agent

import com.mobileagent.agent.tools.RecallHistoryTool
import com.mobileagent.data.db.TokenStatDao
import com.mobileagent.model.AppSettings
import com.mobileagent.model.ROLE_TOOL
import com.mobileagent.model.STATUS_OK
import com.mobileagent.model.TokenStatEntity
import com.mobileagent.model.ToolPermission
import com.mobileagent.model.ToolResult
import com.mobileagent.net.ChatRequest
import com.mobileagent.net.ModelCapabilitiesCache
import com.mobileagent.net.ModelInfo
import com.mobileagent.net.NonStreamChoice
import com.mobileagent.net.NonStreamResponse
import com.mobileagent.net.OpenAiClient
import com.mobileagent.net.RequestTraceRecord
import com.mobileagent.net.RequestTracer
import com.mobileagent.net.StreamEvent
import com.mobileagent.net.WireFunctionCall
import com.mobileagent.net.WireMessage
import com.mobileagent.net.WireToolCall
import com.mobileagent.net.WireUsage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 1.23.34 预算可观测性与策略联动（任务书 3.4/3.6 / 测试场景 15、16、24、25）。
 * 观测走真实 [AgentRunner.run] → [RequestTracer] 请求快照链（流式与非流式各一遍）；
 * 策略联动走真实 [ToolExecutionEngine.executeToolCalls] 交付链。
 */
class BudgetObservabilityV34Test {

    private val json = Json { ignoreUnknownKeys = true }
    private val captured = CopyOnWriteArrayList<RequestTraceRecord>()

    @Before
    fun setUp() {
        ModelCapabilitiesCache.clear()
        RequestTracer.clear()
        captured.clear()
        RequestTracer.sink = { captured.add(it) }
    }

    @After
    fun tearDown() {
        RequestTracer.sink = null
        RequestTracer.clear()
        ModelCapabilitiesCache.clear()
    }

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

    private fun settings(stream: Boolean) = AppSettings(
        baseUrl = "https://obs.example/v1",
        apiKey = "sk-secret-obs",
        providerId = "openai",
        model = "obs-model",
        streamEnabled = stream
    )

    private fun seedCapabilities(s: AppSettings) {
        val scope = ModelCapabilitiesCache.scope(s.apiPath, s.apiKey, s.extraHeaders, s.providerId)
        ModelCapabilitiesCache.put(
            s.baseUrl,
            listOf(ModelInfo(id = "obs-model", contextWindow = 100_000, maxOutputTokens = 8_000)),
            scope = scope
        )
    }

    private class StreamClient : OpenAiClient(baseUrl = "http://localhost", apiKey = "k") {
        override fun stream(request: ChatRequest): Flow<StreamEvent> = flow {
            emit(StreamEvent.Completed("观测回答", emptyList(), finishReason = "stop", usage = WireUsage(120, 30)))
        }
        override fun chat(request: ChatRequest): NonStreamResponse = throw UnsupportedOperationException()
        override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse = chat(request)
    }

    private class NonStreamClient : OpenAiClient(baseUrl = "http://localhost", apiKey = "k") {
        var chatted = false
        override fun stream(request: ChatRequest): Flow<StreamEvent> = flow { }
        override fun chat(request: ChatRequest): NonStreamResponse {
            chatted = true
            return NonStreamResponse(
                choices = listOf(NonStreamChoice(message = WireMessage(role = "assistant", content = JsonPrimitive("观测回答")))),
                usage = WireUsage(120, 30)
            )
        }
        override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse = chat(request)
    }

    /** 场景 25（流式）+ 3.6：真实运行的请求快照带窗口/来源/预留/剩余，且不含凭据与正文。 */
    @Test
    fun `streaming run traces budget provenance without secrets`() = runTest {
        val s = settings(stream = true)
        seedCapabilities(s)
        val store = InMemoryChatStore()
        val runner = AgentRunner(
            store.sessionDao, store.messageDao, store.toolCallDao,
            ToolRegistry { emptyList() }, NoopTokenStatDao(),
            clock = { 1_000L }, clientFactory = { _, _, _, _ -> StreamClient() }
        )
        val events = runner.run(1L, "机密聊天内容XYZ", s, personaPrompt = null).toList()
        assertTrue(events.any { it is AgentEvent.Finished })

        val built = captured.single { it.stage == "built" }
        assertEquals(100_000, built.contextWindowTokens)
        assertEquals("provider", built.windowSource)
        assertEquals(8_000, built.outputReserveTokens)
        assertNotNull(built.budgetRemainingTokens)
        assertTrue(built.budgetRemainingTokens!! > 0)
        // completed 记录沿用同一底本：usage 落账且预算字段不丢。
        val completed = captured.single { it.stage == "completed" }
        assertEquals(120, completed.usagePromptTokens)
        assertEquals(100_000, completed.contextWindowTokens)

        val rendered = captured.joinToString("\n") { it.render() }
        assertTrue(rendered.contains("context_window=100000"))
        assertTrue(rendered.contains("window_source=provider"))
        assertTrue(rendered.contains("output_reserve=8000"))
        assertTrue(rendered.contains("budget_remaining="))
        assertFalse("快照不得含 API Key", rendered.contains("sk-secret-obs"))
        assertFalse("快照不得含 Authorization", rendered.contains("Authorization"))
        assertFalse("快照不得含聊天正文", rendered.contains("机密聊天内容XYZ"))
    }

    /** 场景 25（非流式）：同一预算观测口径，chat 端点路径不回归。 */
    @Test
    fun `non streaming run traces the same budget fields`() = runTest {
        val s = settings(stream = false)
        seedCapabilities(s)
        val client = NonStreamClient()
        val store = InMemoryChatStore()
        val runner = AgentRunner(
            store.sessionDao, store.messageDao, store.toolCallDao,
            ToolRegistry { emptyList() }, NoopTokenStatDao(),
            clock = { 1_000L }, clientFactory = { _, _, _, _ -> client }
        )
        val events = runner.run(1L, "你好", s, personaPrompt = null).toList()
        assertTrue(client.chatted)
        assertTrue(events.any { it is AgentEvent.Finished })
        assertTrue(events.none { it is AgentEvent.Error })
        val built = captured.single { it.stage == "built" }
        assertEquals(100_000, built.contextWindowTokens)
        assertEquals("provider", built.windowSource)
        assertEquals(8_000, built.outputReserveTokens)
        assertFalse(built.stream)
    }

    /** 用户手动窗口（USER）同样可观测：来源标签必须是 user，且不被 Provider 值覆盖。 */
    @Test
    fun `manual window shows user provenance in trace`() = runTest {
        val s = settings(stream = true).copy(contextWindowTokens = 50_000)
        seedCapabilities(s)
        val store = InMemoryChatStore()
        val runner = AgentRunner(
            store.sessionDao, store.messageDao, store.toolCallDao,
            ToolRegistry { emptyList() }, NoopTokenStatDao(),
            clock = { 1_000L }, clientFactory = { _, _, _, _ -> StreamClient() }
        )
        runner.run(1L, "你好", s, personaPrompt = null).toList()
        val built = captured.single { it.stage == "built" }
        assertEquals(50_000, built.contextWindowTokens)
        assertEquals("user", built.windowSource)
    }

    // ---- 场景 15/16：工具输出策略随剩余预算联动（真实交付链）----

    private class BigTool(private val size: Int) : AgentTool {
        override val name = "big"
        override val description = "test"
        override val isReadOnly = true
        override fun properties(): JsonObject = buildJsonObject {}
        override suspend fun invoke(args: JsonObject): ToolResult = ToolResult.ok("x".repeat(size))
    }

    private fun engine(store: InMemoryChatStore, tool: AgentTool) = ToolExecutionEngine(
        toolRegistry = ToolRegistry { listOf(BuiltinToolSource(listOf(tool))) },
        toolCallDao = store.toolCallDao,
        messageDao = store.messageDao,
        clock = { 1_000L },
        browserSiteAllowed = { false },
        parallelGate = Semaphore(4),
        database = null
    )

    private fun runEngine(store: InMemoryChatStore, tool: AgentTool, window: Int, model: String = "gpt-4o-mini"): String {
        val settings = AppSettings(
            enabledTools = setOf(tool.name),
            toolPermission = ToolPermission.ALLOW,
            contextWindowTokens = window,
            model = model
        )
        val wireHistory = mutableListOf<HistoryItem>()
        runBlocking {
            engine(store, tool).executeToolCalls(
                settings = settings,
                outcome = RoundOutcome(
                    content = "",
                    toolCalls = listOf(WireToolCall(id = "call_1", function = WireFunctionCall(name = tool.name, arguments = "{}")))
                ),
                assistantMessageId = 1L,
                sessionId = 7L,
                runScope = RunScope(7L),
                wireHistory = wireHistory,
                sessionApproved = mutableSetOf(),
                autoDenyConfirmation = false,
                readCache = ReadCache(),
                emit = {}
            )
        }
        return (wireHistory.single().wire.content as JsonPrimitive).content
    }

    private fun metaOf(text: String): ToolResultMeta {
        val idx = text.lastIndexOf(TOOL_RESULT_META_TAG)
        assertTrue("缺少结构化摘要块", idx >= 0)
        return json.decodeFromString(ToolResultMeta.serializer(), text.substring(idx + TOOL_RESULT_META_TAG.length).trim())
    }

    /** 场景 15：窗口越小交付越短；全文始终落库并带完整结果引用。 */
    @Test
    fun `delivery shrinks with window while full result stays referenceable`() {
        val wideStore = InMemoryChatStore()
        val narrowStore = InMemoryChatStore()
        val wide = runEngine(wideStore, BigTool(200_000), window = 8_000)
        val narrow = runEngine(narrowStore, BigTool(200_000), window = 2_000)
        assertTrue("小窗口交付必须更短：${wide.length} vs ${narrow.length}", narrow.length < wide.length)
        listOf(wide to wideStore, narrow to narrowStore).forEach { (text, store) ->
            val meta = metaOf(text)
            assertNotNull(meta.fullResultRef)
            assertTrue(meta.hasMore)
            val strategy = meta.extensions["strategy"]
            assertTrue("策略必须可观测：$strategy", strategy in setOf("PAGED", "SUMMARY", "SUMMARY_WITH_REFERENCE", "TRUNCATE"))
            assertEquals(200_000, store.recordedMessages.single { it.role == ROLE_TOOL }.content.length)
        }
    }

    /** 场景 16：凭引用分页读回完整内容；跨会话读取被拒绝。 */
    @Test
    fun `ref paging reassembles full result and cross session read is rejected`() = runBlocking {
        val store = InMemoryChatStore()
        val text = runEngine(store, BigTool(200_000), window = 8_000)
        val meta = metaOf(text)
        val persisted = store.recordedMessages.single { it.role == ROLE_TOOL }
        assertEquals(ToolResultRefs.of(persisted.id), meta.fullResultRef)

        val recall = RecallHistoryTool(store.messageDao, sessionIdProvider = { 7L })
        val assembled = StringBuilder()
        var offset = 0
        var guard = 0
        while (guard++ < 40) {
            val page = recall.invoke(buildJsonObject {
                put("full_result_ref", meta.fullResultRef!!)
                put("offset", offset)
                put("max_chars", 12_000)
            })
            assertFalse(page.isError)
            val pm = metaOf(page.text)
            val start = pm.currentRange!!.substringBefore('–').toInt()
            val end = pm.currentRange!!.substringAfter('–').toInt()
            assembled.append(persisted.content, start, end)
            if (!pm.hasMore) break
            offset = pm.extensions["next_offset"]!!.toInt()
        }
        assertEquals("x".repeat(200_000), assembled.toString())

        // 会话 8 拿着会话 7 的引用 → 统一拒绝，不泄露内容。
        val intruder = RecallHistoryTool(store.messageDao, sessionIdProvider = { 8L })
        val rejected = intruder.invoke(buildJsonObject { put("full_result_ref", meta.fullResultRef!!) })
        assertTrue(rejected.isError)
        assertFalse(rejected.text.contains("x".repeat(1_000)))
    }

    /** 场景 24（交付侧）：窗口未知（旧 Provider + 自定义模型）时信封链路保守降级但照常工作。 */
    @Test
    fun `unknown window still delivers envelope and persists full result`() {
        val store = InMemoryChatStore()
        val text = runEngine(store, BigTool(200_000), window = 0, model = "legacy-no-meta-model")
        val meta = metaOf(text)
        assertNotNull(meta.fullResultRef)
        assertTrue(text.length < 200_000)
        val persisted = store.recordedMessages.single { it.role == ROLE_TOOL }
        assertEquals(200_000, persisted.content.length)
        assertEquals(STATUS_OK, persisted.status)
    }
}