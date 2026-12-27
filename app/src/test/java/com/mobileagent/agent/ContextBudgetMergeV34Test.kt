package com.mobileagent.agent

import com.mobileagent.data.db.TokenStatDao
import com.mobileagent.model.AppSettings
import com.mobileagent.model.TokenStatEntity
import com.mobileagent.net.ChatRequest
import com.mobileagent.net.ModelCapabilitiesCache
import com.mobileagent.net.ModelInfo
import com.mobileagent.net.NonStreamChoice
import com.mobileagent.net.NonStreamResponse
import com.mobileagent.net.OpenAiClient
import com.mobileagent.net.RequestTraceRecord
import com.mobileagent.net.RequestTracer
import com.mobileagent.net.StreamEvent
import com.mobileagent.net.WireMessage
import com.mobileagent.net.WireUsage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 1.23.34 合并修复：动态上下文预算闭环（合并计划书 4.2）。
 * - 输出预留唯一口径 [RequestBudget.effectiveOutputReserve]：effort → max_output → 半窗口；
 * - 预检（estimate）与预算计划（plan）同一口径，不再各自钳制撞墙；
 * - 显式安全余量 = 窗口 5%，输入额度 = 窗口 − 预留 − 余量；
 * - 缺失输出限制的小窗口模型不再被固定 65,536 预留误拒绝（真实运行验证，流式/非流式）；
 * - 请求快照新增 input_budget/safety_margin/budget_sources/budget 分项，且不含凭据与正文。
 */
class ContextBudgetMergeV34Test {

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

    private fun putFor(settings: AppSettings, vararg infos: ModelInfo) {
        val scope = ModelCapabilitiesCache.scope(settings.apiPath, settings.apiKey, settings.extraHeaders, settings.providerId)
        ModelCapabilitiesCache.put(settings.baseUrl, infos.toList(), scope = scope)
    }

    private fun settings(model: String, stream: Boolean = true) = AppSettings(
        baseUrl = "https://merge-budget.example/v1",
        apiKey = "sk-secret-merge",
        providerId = "openai",
        model = model,
        streamEnabled = stream
    )

    // ---- 输出预留唯一口径（纯函数边界）----

    @Test
    fun `effective output reserve applies three clamps in order`() {
        // 小窗口 + 缺失输出限制：四分之一窗口钳制（1.23.36），不再固定 65536 吃光窗口。
        assertEquals(2_000, RequestBudget.effectiveOutputReserve(8_000, null, 65_536))
        // 模型声明很小的 max_output → 收紧到它。
        assertEquals(2_000, RequestBudget.effectiveOutputReserve(32_000, 2_000, 65_536))
        // max_output 比窗口比例还大 → 窗口比例更紧。
        assertEquals(2_000, RequestBudget.effectiveOutputReserve(8_000, 20_000, 65_536))
        // 窗口未知：保持旧 Provider 保守降级，不做半窗口钳制。
        assertEquals(65_536, RequestBudget.effectiveOutputReserve(0, null, 65_536))
        // 大窗口：effort 预留照常，但仍受 25% 窗口比例约束（200000×0.25=50000）。
        assertEquals(50_000, RequestBudget.effectiveOutputReserve(200_000, null, 65_536))
        // effort 预留先钳在 MAX_OUTPUT_RESERVE（窗口足够大，比例钳制不生效）。
        assertEquals(RequestBudget.MAX_OUTPUT_RESERVE, RequestBudget.effectiveOutputReserve(600_000, null, 300_000))
        // 极小窗口不为零（至少保 1 token 输出空间）。
        assertEquals(1, RequestBudget.effectiveOutputReserve(1, null, 65_536))
    }

    /** 预检与预算计划同一口径：同一模型同一输入，两层预留/余量/输入额度完全一致。 */
    @Test
    fun `precheck estimate and budget plan share one reserve caliber`() {
        val s = settings("small-window-model")
        putFor(s, ModelInfo(id = "small-window-model", contextWindow = 8_000))
        val candidate = ContextBudgetManager.plan(s).candidates.single()
        assertEquals(2_000, candidate.outputReserveTokens)
        assertEquals(400, candidate.safetyMarginTokens)
        assertEquals(5_600, candidate.inputBudgetTokens)

        val request = ChatRequest(model = "small-window-model", messages = listOf(WireMessage(role = "user", content = JsonPrimitive("你好"))))
        val estimate = RequestBudget.estimate(request, 8_000, null, RequestBudget.HIGH_EFFORT_OUTPUT_RESERVE)
        assertEquals(candidate.outputReserveTokens, estimate.reservedOutputTokens)
        assertEquals(candidate.safetyMarginTokens, estimate.safetyMarginTokens)
        assertEquals(candidate.inputBudgetTokens, estimate.allowedInputTokens)
        assertFalse("小输入不得被误拒绝", estimate.exceeds)
    }

    /** 调整原因可解释：未知窗口降级 / max_output 钳制 / 半窗口钳制各自落标签。 */
    @Test
    fun `adjustment reasons explain every clamp`() {
        val unknown = ContextBudgetManager.plan(settings("my-private-model-v9")).candidates.single()
        assertTrue("window_unknown_legacy_fallback" in unknown.adjustments)
        assertEquals(0, unknown.safetyMarginTokens)
        assertEquals(0, unknown.inputBudgetTokens)

        val capped = settings("capped-output")
        putFor(capped, ModelInfo(id = "capped-output", contextWindow = 128_000, maxOutputTokens = 2_000))
        val c1 = ContextBudgetManager.plan(capped).candidates.single()
        assertTrue("output_reserve_capped_by_max_output" in c1.adjustments)
        assertFalse("output_reserve_capped_by_window_ratio" in c1.adjustments)

        val half = settings("half-window")
        putFor(half, ModelInfo(id = "half-window", contextWindow = 32_000))
        val c2 = ContextBudgetManager.plan(half).candidates.single()
        assertTrue("output_reserve_capped_by_window_ratio" in c2.adjustments)
        // 32000 × 0.25 = 8000（1.23.36：半窗改四分之一窗）
        assertEquals(8_000, c2.outputReserveTokens)
        // explain() 带原因与估算口径，且不含凭据。
        val explain = ContextBudgetManager.plan(half).explain()
        assertTrue(explain.contains("reason=output_reserve_capped_by_window_ratio"))
        assertTrue(explain.contains("estimate=2.5chars/token+margin5%"))
        assertFalse(explain.contains("sk-secret-merge"))
    }

    // ---- 真实运行：小窗口 + 缺失输出限制不再误拒绝（流式与非流式）----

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

    private class SmallStreamClient : OpenAiClient(baseUrl = "http://localhost", apiKey = "k") {
        override fun stream(request: ChatRequest): Flow<StreamEvent> = flow {
            emit(StreamEvent.Completed("小窗口回答", emptyList(), finishReason = "stop", usage = WireUsage(100, 20)))
        }
        override fun chat(request: ChatRequest): NonStreamResponse = throw UnsupportedOperationException()
        override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse = chat(request)
    }

    private class SmallNonStreamClient : OpenAiClient(baseUrl = "http://localhost", apiKey = "k") {
        var chatted = false
        override fun stream(request: ChatRequest): Flow<StreamEvent> = flow { }
        override fun chat(request: ChatRequest): NonStreamResponse {
            chatted = true
            return NonStreamResponse(
                choices = listOf(NonStreamChoice(message = WireMessage(role = "assistant", content = JsonPrimitive("小窗口回答")))),
                usage = WireUsage(100, 20)
            )
        }
        override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse = chat(request)
    }

    private fun runner(client: OpenAiClient, store: InMemoryChatStore) = AgentRunner(
        store.sessionDao, store.messageDao, store.toolCallDao,
        ToolRegistry { emptyList() }, NoopTokenStatDao(),
        clock = { 1_000L }, clientFactory = { _, _, _, _ -> client }
    )

    /** 回归修复点：窗口 8000、无 max_output 的模型，小输入必须照常完成（旧固定 65536 预留会误拒绝）。 */
    @Test
    fun `real streaming run completes on small window without output limit`() = runTest {
        val s = settings("tiny-no-limit")
        putFor(s, ModelInfo(id = "tiny-no-limit", contextWindow = 8_000))
        val events = runner(SmallStreamClient(), InMemoryChatStore()).run(1L, "你好", s, personaPrompt = null).toList()
        assertTrue(events.any { it is AgentEvent.Finished })
        assertTrue("不得误报预算不足：$events", events.none { it is AgentEvent.Error })
    }

    /** 同一修复在非流式路径同样生效（两条路径共用同一预检口径）。 */
    @Test
    fun `real non streaming run completes on small window without output limit`() = runTest {
        val s = settings("tiny-no-limit", stream = false)
        putFor(s, ModelInfo(id = "tiny-no-limit", contextWindow = 8_000))
        val client = SmallNonStreamClient()
        val events = runner(client, InMemoryChatStore()).run(1L, "你好", s, personaPrompt = null).toList()
        assertTrue(client.chatted)
        assertTrue(events.any { it is AgentEvent.Finished })
        assertTrue(events.none { it is AgentEvent.Error })
    }

    /** 请求快照新增分项：输入额度/安全余量/来源摘要/预算摘要，全部脱敏。 */
    @Test
    fun `trace carries input budget breakdown without secrets or chat content`() = runTest {
        val s = settings("merge-obs-model")
        putFor(s, ModelInfo(id = "merge-obs-model", contextWindow = 100_000, maxOutputTokens = 8_000))
        val events = runner(SmallStreamClient(), InMemoryChatStore()).run(1L, "机密合并正文ABC", s, personaPrompt = null).toList()
        assertTrue(events.any { it is AgentEvent.Finished })

        val built = captured.single { it.stage == "built" }
        // 输入额度 = 100000 − 8000（max_output 钳制）− 5000（5% 余量）。
        assertEquals(87_000, built.inputBudgetTokens)
        assertEquals(5_000, built.safetyMarginTokens)
        assertEquals(8_000, built.outputReserveTokens)
        assertNotNull(built.budgetSources)
        assertTrue(built.budgetSources!!.contains("context_window=provider"))
        assertNotNull(built.budgetSummary)
        assertTrue(built.budgetSummary!!.contains("window=100000"))
        assertTrue(built.budgetSummary!!.contains("margin=5000"))
        assertTrue(built.budgetSummary!!.contains("estimate=2.5chars/token+margin5%"))

        val rendered = captured.joinToString("\n") { it.render() }
        assertTrue(rendered.contains("input_budget=87000"))
        assertTrue(rendered.contains("safety_margin=5000"))
        assertTrue(rendered.contains("budget_sources="))
        assertFalse("快照不得含 API Key", rendered.contains("sk-secret-merge"))
        assertFalse("快照不得含 Authorization", rendered.contains("Authorization"))
        assertFalse("快照不得含聊天正文", rendered.contains("机密合并正文ABC"))
    }
}