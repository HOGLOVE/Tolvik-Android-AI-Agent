package com.mobileagent.agent

import com.mobileagent.model.AppSettings
import com.mobileagent.model.PerfMode
import com.mobileagent.model.ROLE_TOOL
import com.mobileagent.model.ToolPermission
import com.mobileagent.model.ToolResult
import com.mobileagent.net.WireFunctionCall
import com.mobileagent.net.WireToolCall
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * 并行工具调用的预算竞争（1.23.33 融合修订版，任务书 Batch 5 / 测试清单
 * 「并行预算」「预算耗尽」「错误处理」）。
 *
 * 全部走**真实** ToolExecutionEngine.executeToolCalls 并行分支 + InMemoryChatStore
 * 落库路径。核心断言：一轮内所有交付文本长度之和 ≤ 该轮预算种子总额。
 * 1.23.33 初版的缺陷正是「每个并行任务各拿一份未扣减的窗口份额快照」，
 * 单条看着都合规，合起来必然突破窗口。
 */
class ToolOutputParallelBudgetTest {

    /** 记录每一次真实交付（轮间裁剪会改写列表，因此单独留痕）。 */
    private class RecordingHistory : ArrayList<HistoryItem>() {
        val delivered = mutableListOf<HistoryItem>()
        override fun add(element: HistoryItem): Boolean {
            delivered += element
            return super.add(element)
        }
    }

    private class SizedTool(
        override val name: String,
        private val size: Int,
        private val payload: String = "x",
        private val delayMs: Long = 0,
        private val fail: Boolean = false
    ) : AgentTool {
        override val description = "并行预算测试工具"
        override val isReadOnly = true
        override fun properties(): JsonObject = buildJsonObject {}
        override suspend fun invoke(args: JsonObject): ToolResult {
            if (delayMs > 0) delay(delayMs)
            if (fail) return ToolResult.error("exit=1\nerror: $name 执行失败\n" + payload.repeat(size))
            return ToolResult.ok(payload.repeat(size))
        }
    }

    private fun engine(store: InMemoryChatStore, tools: List<AgentTool>, permits: Int = 8) = ToolExecutionEngine(
        toolRegistry = ToolRegistry { listOf(BuiltinToolSource(tools)) },
        toolCallDao = store.toolCallDao,
        messageDao = store.messageDao,
        clock = { 1_000L },
        browserSiteAllowed = { false },
        parallelGate = Semaphore(permits),
        database = null
    )

    private fun settings(tools: List<AgentTool>, window: Int) = AppSettings(
        enabledTools = tools.map { it.name }.toSet(),
        toolPermission = ToolPermission.ALLOW,
        perfMode = PerfMode.FAST,
        contextWindowTokens = window,
        streamEnabled = true
    )

    private fun text(item: HistoryItem): String = (item.wire.content as JsonPrimitive).content

    /** 与引擎内部同口径地算出本轮预算种子总额（含协议池）。 */
    private fun seedTotal(
        engine: ToolExecutionEngine,
        settings: AppSettings,
        history: List<HistoryItem>,
        systemChars: Int
    ): Int {
        val chain = resolveRequestChainContextBudget(settings)
        return seedToolOutputBudget(
            historyUsedChars = history.sumOf { historyItemChars(it) },
            historyBudgetChars = chain.historyChars,
            inputChars = chain.inputChars,
            systemChars = systemChars,
            toolSchemaChars = toolSchemaChars(engine.toolSchemas(settings))
        ).remainingChars
    }

    private fun run(
        tools: List<AgentTool>,
        window: Int,
        systemChars: Int = 0,
        prefill: List<HistoryItem> = emptyList(),
        permits: Int = 8
    ): Triple<RecordingHistory, InMemoryChatStore, Int> {
        val store = InMemoryChatStore()
        val eng = engine(store, tools, permits)
        val cfg = settings(tools, window)
        val history = RecordingHistory()
        history.addAll(prefill)
        val seed = seedTotal(eng, cfg, prefill, systemChars)
        val outcome = RoundOutcome(
            content = "",
            toolCalls = tools.mapIndexed { i, t ->
                WireToolCall(id = "call_$i", function = WireFunctionCall(name = t.name, arguments = "{}"))
            }
        )
        runBlocking {
            eng.executeToolCalls(
                settings = cfg,
                outcome = outcome,
                assistantMessageId = 1L,
                sessionId = 7L,
                runScope = RunScope(7L),
                wireHistory = history,
                sessionApproved = mutableSetOf(),
                autoDenyConfirmation = false,
                readCache = ReadCache(),
                emit = {},
                systemPromptChars = systemChars
            )
        }
        return Triple(history, store, seed)
    }

    private fun assertWithinBudget(history: RecordingHistory, seed: Int, label: String) {
        val total = history.delivered.sumOf { text(it).length }
        // 预算耗尽时协议仍要求每条 tool 消息非空，且必须是模型读得懂的最短提示
        // （至多 MIN_DELIVERY_CHARS，不再是 1 个字符——1 字符在模型眼里就是「工具返回空」）。
        // 这是唯一允许的协议最小开销，有上界；预算充足时仍必须严格不超预算。
        val protocolAllowance =
            if (seed < history.delivered.size * MIN_DELIVERY_CHARS) history.delivered.size * MIN_DELIVERY_CHARS else 0
        assertTrue("$label：交付合计 $total 超过预算种子 $seed（协议最小开销上限 $protocolAllowance）", total <= seed + protocolAllowance)
        assertTrue(history.delivered.isNotEmpty())
        history.delivered.forEach { assertTrue("$label：tool 正文不得为空", text(it).isNotEmpty()) }
    }

    /** 5.1  stress #1：8 个并行大结果，宽窗口下合计仍不得突破预算。 */
    @Test
    fun `stress 1 eight parallel large results stay within budget`() {
        val tools = (1..8).map { SizedTool("p$it", 60_000) }
        val (history, store, seed) = run(tools, window = 32_000)
        assertEquals(8, history.delivered.size)
        assertWithinBudget(history, seed, "stress1")
        // 全文必须逐条落库，不能因为预算不足而丢失
        assertEquals(8, store.recordedMessages.count { it.role == ROLE_TOOL })
        store.recordedMessages.filter { it.role == ROLE_TOOL }.forEach { assertEquals(60_000, it.content.length) }
    }

    /** 5.2 stress #2：16 个并行结果 + 小窗口：后面的必须降级为最短提示而不是各拿满额。
     *  1.23.34 合并修复：窗口 20K（输出预留半窗口钳制后输入额度 30K 字符），
     *  预占 15K 字符后剩余预算只够前面几条，后面的继续收紧。 */
    @Test
    fun `stress 2 sixteen parallel results under tiny window degrade instead of overflowing`() {
        val tools = (1..24).map { SizedTool("t$it", 40_000) }
        // 先占掉一部分上下文：剩余预算必须只够前面几条，后面的继续收紧
        val prefill = listOf(
            HistoryItem(wire = com.mobileagent.net.WireMessage(role = "user", content = JsonPrimitive("u".repeat(15_000))))
        )
        val (history, store, seed) = run(tools, window = 20_000, prefill = prefill)
        assertEquals(24, history.delivered.size)
        assertWithinBudget(history, seed, "stress2")
        val lengths = history.delivered.map { text(it).length }
        assertTrue("必须出现明显收紧的交付：$lengths", lengths.min() < lengths.max())
        assertTrue("最后一条必须远小于第一条：$lengths", lengths.last() < lengths.first())
        assertEquals(24, store.recordedMessages.count { it.role == ROLE_TOOL && it.content.length == 40_000 })
    }

    /** 5.2 stress #2b（1.23.34 合并修复）：极小窗口 + 预占超出输入额度 → 全部降级为
     *  最短引用提示，而不是旧口径「预留吃光窗口 → 输入护栏失效 → 反而放行大交付」。 */
    @Test
    fun `stress 2b exhausted input budget degrades every result to minimal reference`() {
        val tools = (1..24).map { SizedTool("t$it", 40_000) }
        val prefill = listOf(
            HistoryItem(wire = com.mobileagent.net.WireMessage(role = "user", content = JsonPrimitive("u".repeat(15_000))))
        )
        val (history, store, seed) = run(tools, window = 1_000, prefill = prefill)
        assertEquals(24, history.delivered.size)
        assertWithinBudget(history, seed, "stress2b")
        val lengths = history.delivered.map { text(it).length }
        assertTrue("输入额度耗尽时所有交付必须收紧到最短提示：$lengths", lengths.max() <= MIN_DELIVERY_CHARS)
        // 回归（工具返回空）：耗尽时每条交付必须是模型能读懂的提示，不能退化成 1 个字符
        assertTrue("耗尽时交付不得退化成近乎空串：$lengths", lengths.min() >= 16)
        assertEquals(24, store.recordedMessages.count { it.role == ROLE_TOOL && it.content.length == 40_000 })
    }

    /** 5.3 stress #3：中文/Emoji 混排 + 大小不一，token 口径同样不得突破。 */
    @Test
    fun `stress 3 mixed cjk and emoji parallel results stay within budget`() {
        val tools = listOf(
            SizedTool("cjk", 30_000, "中"),
            SizedTool("emoji", 10_000, "😀"),
            SizedTool("ascii", 80_000, "a"),
            SizedTool("small", 200, "b"),
            SizedTool("cjk2", 25_000, "文"),
            SizedTool("mixed", 45_000, "q")
        )
        val (history, _, seed) = run(tools, window = 8_000)
        assertEquals(6, history.delivered.size)
        assertWithinBudget(history, seed, "stress3")
    }

    /** 5.4 stress #4：慢工具与失败工具不得破坏其他工具的预算账。 */
    @Test
    fun `stress 4 slow and failing tools do not corrupt others budget`() {
        val tools = listOf(
            SizedTool("slow", 50_000, delayMs = 120),
            SizedTool("boom", 30_000, fail = true),
            SizedTool("fast1", 50_000),
            SizedTool("fast2", 50_000),
            SizedTool("fast3", 50_000),
            SizedTool("fast4", 50_000),
            SizedTool("fast5", 50_000),
            SizedTool("fast6", 50_000)
        )
        val (history, store, seed) = run(tools, window = 16_000, permits = 8)
        assertEquals(8, history.delivered.size)
        assertWithinBudget(history, seed, "stress4")
        // 失败结果错因必须可见，且落库为错误
        val failed = history.delivered.first { text(it).contains("boom 执行失败") }
        assertTrue(text(failed).contains("error:"))
        assertEquals(1, store.recordedMessages.count { it.status == com.mobileagent.model.STATUS_ERROR })
        // 交付顺序 = 调用顺序（慢工具不改变回灌顺序）
        assertEquals(tools.map { it.name }, history.delivered.map { it.wire.name })
    }

    /** 5.5 stress #5：已有大历史占位时，剩余预算必须先扣历史再分配。 */
    @Test
    fun `stress 5 existing history is deducted before parallel delivery`() {
        val tools = (1..10).map { SizedTool("h$it", 50_000) }
        val prefill = listOf(
            HistoryItem(wire = com.mobileagent.net.WireMessage(role = "user", content = JsonPrimitive("u".repeat(20_000)))),
            HistoryItem(wire = com.mobileagent.net.WireMessage(role = "assistant", content = JsonPrimitive("a".repeat(10_000))))
        )
        val (history, _, seed) = run(tools, window = 128_000, systemChars = 6_000, prefill = prefill)
        assertEquals(10, history.delivered.size)
        assertTrue("本用例要求预算为正，否则退化为协议最小交付", seed > 0)
        assertWithinBudget(history, seed, "stress5")
        val withoutHistory = seedTotal(
            engine(InMemoryChatStore(), tools), settings(tools, 128_000), emptyList(), 6_000
        )
        assertTrue("有历史时预算必须更小：$seed vs $withoutHistory", seed < withoutHistory)
    }

    /** 5.6 stress #6：同一输入重复跑 5 轮，交付文本必须逐字一致（前缀缓存确定性）。 */
    @Test
    fun `stress 6 repeated parallel rounds render byte-identical envelopes`() {
        val tools = (1..8).map { SizedTool("d$it", 45_000) }
        val baseline = run(tools, window = 12_000).first.delivered.map { text(it) }
        repeat(4) {
            val again = run(tools, window = 12_000).first.delivered.map { text(it) }
            assertEquals("并行交付必须确定性可重放", baseline, again)
        }
    }

    /** 5.7 分配器自身的并发压力：64 个协程同时 reserve/settle，账不得错。 */
    @Test
    fun `stress 7 concurrent reserve and settle never overdraw the ledger`() = runBlocking {
        val initialChars = 50_000
        val initialTokens = 20_000
        val ledger = ToolOutputBudgetLedger(initialChars, initialTokens)
        val delivered = AtomicInteger(0)
        coroutineScope {
            (1..64).map { i ->
                async {
                    val reservation = ledger.reserve(5_000)
                    // 模拟渲染耗时，放大竞争窗口
                    delay((i % 5).toLong())
                    val actual = "x".repeat(reservation.grantedChars / 2)
                    ledger.settle(reservation, actual)
                    delivered.addAndGet(actual.length)
                }
            }.forEach { it.await() }
        }
        assertTrue("并发交付合计 ${delivered.get()} 超过初始 $initialChars", delivered.get() <= initialChars)
        assertTrue(ledger.snapshot().remainingChars >= 0)
        assertTrue(ledger.snapshot().remainingTokens >= 0)
        // 账目守恒：剩余 + 已交付 = 初始
        assertEquals(initialChars, ledger.snapshot().remainingChars + delivered.get())
    }

    /** 5.8 取消的工具不得扣预算：取消传播出去，其他工具账目不受影响。 */
    @Test
    fun `cancelled tool does not consume budget`() = runBlocking {
        val ledger = ToolOutputBudgetLedger(10_000, 4_000)
        val before = ledger.snapshot()
        // 预留发生在主协程（确定性），执行体随后被取消 → 永远不会交付
        val reservation = ledger.reserve(1_000)
        val granted = reservation.grantedChars
        assertEquals(1_000, granted)
        val job = async {
            delay(5_000)
            error("不应到达")
        }
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
        // 未交付前额度保持扣减状态，不会被取消路径悄悄吞掉
        assertEquals(before.remainingChars - granted, ledger.snapshot().remainingChars)
        // 取消路径必须显式结算（交付空文本）→ 额度全额归还，账回到原点
        ledger.settle(reservation, "")
        assertEquals(before.remainingChars, ledger.snapshot().remainingChars)
        assertTrue(ledger.snapshot().remainingChars >= 0)
    }

    /** 5.9 并行不得被不合理地限流：只读工具仍走并行分支（条数与顺序均不变）。 */
    @Test
    fun `parallel branch is still taken for read only tools`() {
        val tools = (1..6).map { SizedTool("par$it", 1_000) }
        val (history, store, _) = run(tools, window = 64_000)
        assertEquals(6, history.delivered.size)
        assertEquals(tools.map { it.name }, history.delivered.map { it.wire.name })
        // 小结果在宽窗口下应原样 FULL 交付（并行没有被降级成摘要）
        history.delivered.forEach { assertFalse(text(it).contains(TOOL_RESULT_META_TAG)) }
        assertEquals(6, store.recordedToolCalls.size)
    }
}