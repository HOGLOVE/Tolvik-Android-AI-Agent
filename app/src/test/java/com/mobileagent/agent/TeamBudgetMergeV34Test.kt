package com.mobileagent.agent

import com.mobileagent.data.db.TokenStatDao
import com.mobileagent.model.AppSettings
import com.mobileagent.model.ToolPermission
import com.mobileagent.model.ToolResult
import com.mobileagent.model.TokenStatEntity
import com.mobileagent.net.ChatRequest
import com.mobileagent.net.ModelCapabilitiesCache
import com.mobileagent.net.NonStreamResponse
import com.mobileagent.net.OpenAiClient
import com.mobileagent.net.StreamEvent
import com.mobileagent.net.WireFunctionCall
import com.mobileagent.net.WireToolCall
import com.mobileagent.net.WireUsage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * 1.23.34 合并修复：团队预算硬控制（合并计划书 4.4）。
 * - 原子预留 [TeamBudgetLedger.reserve]：检查与占用同一把锁，并发不超支；
 * - settle/release 幂等；finish 释放在途预留；重试/多轮记账单调；
 * - 优先级 × 需求权重分配；
 * - usage 缺失 → 保守估算结算（绝不当零），真实 runTeam 执行链验证；
 * - 成员失败只退预留不记账，不拖垮其他成员。
 */
class TeamBudgetMergeV34Test {

    @Before fun setUp() = ModelCapabilitiesCache.clear()
    @After fun tearDown() = ModelCapabilitiesCache.clear()

    // ---- 原子预留与幂等结算（纯账本）----

    /** 并发预留不超支：20 个并发请求抢 10000 总额，恰好 10 个获准，预留计入耗尽判定。 */
    @Test
    fun `concurrent reservations never overspend`() = runTest {
        val ledger = TeamBudgetLedger(planTeamBudget(10_000, listOf(10), maxRounds = 4))
        val granted = ConcurrentLinkedQueue<Long>()
        val jobs = List(20) {
            launch {
                val id = ledger.reserve(0, 1_000).id
                if (id != 0L) granted.add(id)
            }
        }
        jobs.joinAll()
        assertEquals("恰好 10 个预留获准", 10, granted.size)
        assertEquals(10_000, ledger.teamReserved())
        assertTrue("在途预留必须计入耗尽判定（防并发双过）", ledger.teamExhausted())
        assertTrue(ledger.memberExhausted(0))
        assertEquals(0, ledger.teamUsed())
        // 结算后预留归零、消耗入账，额度重新可用。
        granted.forEach { ledger.settle(it, 400, 100) }
        assertEquals(0, ledger.teamReserved())
        assertEquals(5_000, ledger.teamUsed())
        assertFalse(ledger.teamExhausted())
    }

    /** settle/release 幂等：重复结算不重复记账；已结算/已释放的 id 再操作一律忽略。 */
    @Test
    fun `settle and release are idempotent`() {
        val ledger = TeamBudgetLedger(planTeamBudget(30_000, listOf(10, 10), maxRounds = 4))
        val id = ledger.reserve(0, 1_000).id
        assertTrue(id > 0)
        ledger.settle(id, 100, 50)
        ledger.settle(id, 100, 50)
        ledger.release(id)
        assertEquals("重复 settle 不得重复记账", 150, ledger.memberUsed(0))
        assertEquals(0, ledger.teamReserved())

        val id2 = ledger.reserve(0, 1_000).id
        ledger.release(id2)
        ledger.release(id2)
        ledger.settle(id2, 999, 999)
        assertEquals("release 后再 settle 必须忽略", 150, ledger.memberUsed(0))
        assertEquals(0, ledger.teamReserved())
        // 非法 id 不产生任何效果。
        ledger.settle(9_999L, 100, 100)
        ledger.release(9_999L)
        assertEquals(150, ledger.teamUsed())
    }

    /** finish 释放在途预留并回收未用份额；已释放的预留 id 后续结算忽略；重复 finish 不重复回收。 */
    @Test
    fun `finish releases pending reservations and reclaims once`() {
        val ledger = TeamBudgetLedger(planTeamBudget(30_000, listOf(10, 10), maxRounds = 4))
        val id = ledger.reserve(0, 5_000).id
        assertEquals(5_000, ledger.teamReserved())
        ledger.finish(0)
        assertEquals("成员结束必须释放在途预留", 0, ledger.teamReserved())
        assertEquals(30_000, ledger.memberAllocation(1))
        ledger.settle(id, 9_999, 9_999)
        assertEquals("已释放的预留不得再入账", 0, ledger.teamUsed())
        ledger.finish(0)
        assertEquals(30_000, ledger.memberAllocation(1))
        // 结束后的成员不能再预留。
        assertEquals(0L, ledger.reserve(0, 100).id)
    }

    /** 多轮/重试各自预留各自结算：消耗单调累加，绝不清零。 */
    @Test
    fun `successive rounds accumulate monotonically`() {
        val ledger = TeamBudgetLedger(planTeamBudget(30_000, listOf(10), maxRounds = 4))
        val r1 = ledger.reserve(0, 2_000).id
        ledger.settle(r1, 1_000, 200)
        val r2 = ledger.reserve(0, 2_000).id
        ledger.settle(r2, 1_500, 300, estimated = true)
        assertEquals(3_000, ledger.memberUsed(0))
        assertEquals(500, ledger.memberOutputUsed(0))
        assertTrue(ledger.statsLine().contains("estimated_settlements=1"))
        assertTrue(ledger.statsLine().contains("team_reserved=0"))
    }

    /** 优先级 × 需求权重：同等需求下高优先级成员拿更大份额，总和仍 ≤ 团队预算。 */
    @Test
    fun `priority multiplies demand weight without overspending`() {
        val plan = planTeamBudget(100_000, listOf(10, 10), maxRounds = 4, priorities = listOf(0, 3))
        // 地板 2000×2，剩余 96000 按 1:4 → 19200 / 76800。
        assertEquals(21_200, plan.subtasks[0].tokenBudget)
        assertEquals(78_800, plan.subtasks[1].tokenBudget)
        assertTrue(plan.allocatedTokens <= plan.totalTokens!!)
        // 不传优先级 = 旧行为：均分。
        val legacy = planTeamBudget(100_000, listOf(10, 10), maxRounds = 4)
        assertEquals(listOf(50_000, 50_000), legacy.subtasks.map { it.tokenBudget })
    }

    // ---- 真实 runTeam 执行链：usage 缺失估算结算 + 失败释放 ----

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

    private class EchoTool : AgentTool {
        val invocations = AtomicInteger()
        override val name = "echo"
        override val description = "回显"
        override val isReadOnly = true
        override fun properties(): JsonObject = buildJsonObject {}
        override suspend fun invoke(args: JsonObject): ToolResult {
            invocations.incrementAndGet()
            return ToolResult.ok("ok")
        }
    }

    private class TeamClient(
        private val script: suspend (key: String, round: Int) -> List<StreamEvent>
    ) : OpenAiClient(baseUrl = "http://localhost", apiKey = "k") {
        private val counts = ConcurrentHashMap<String, AtomicInteger>()
        val requests = AtomicInteger()
        override fun stream(request: ChatRequest): Flow<StreamEvent> = flow {
            requests.incrementAndGet()
            val task = request.messages.firstOrNull { it.role == "user" }?.content?.toString().orEmpty()
            val key = listOf("任务A", "任务B").firstOrNull { task.contains(it) } ?: error("未知任务：$task")
            val round = counts.getOrPut(key) { AtomicInteger() }.getAndIncrement()
            script(key, round).forEach { emit(it) }
        }
        override fun chat(request: ChatRequest): NonStreamResponse = throw UnsupportedOperationException()
        override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse = chat(request)
    }

    private fun settings() = AppSettings(
        baseUrl = "https://api.openai.com/v1",
        apiKey = "k",
        providerId = "openai",
        model = "team-merge-model",
        enabledTools = setOf("echo"),
        toolPermission = ToolPermission.ALLOW,
        maxToolRounds = 6
    )

    private fun runner(
        client: OpenAiClient,
        tool: EchoTool,
        configuredBudget: Int = 1_000_000
    ) = SubAgentRunner(
        registryProvider = { ToolRegistry { listOf(BuiltinToolSource(listOf(tool))) } },
        tokenStatDao = NoopTokenStatDao(),
        // configured 为有限大值时，resolveBudget 会取 min(configured, requested)，
        // 各用例传入的 budgetTokens 才能生效；不能用 0（新版 0 = 真不限，忽略 requested）。
        budgetProvider = { configuredBudget },
        clientFactory = { _, _, _, _ -> client }
    )

    private fun call(id: String) =
        WireToolCall(id = id, function = WireFunctionCall(name = "echo", arguments = "{\"q\":\"1\"}"))

    /**
     * usage 缺失绝不当零：30000 字符输出按 2.5 字符/token 估算 ≈ 12000 tokens，
     * 第一轮即烧穿 8000 预算 → 第二轮硬停，已执行的工具结果保留，摘要带预算行。
     */
    @Test
    fun `missing usage settles conservative estimate and hard stops next round`() = runTest {
        val tool = EchoTool()
        val client = TeamClient { _, round ->
            listOf(
                StreamEvent.Completed(
                    "x".repeat(30_000), listOf(call("c$round")),
                    finishReason = "tool_calls", usage = null
                )
            )
        }
        val runner = runner(client, tool)
        val digest = runner.runTeam(
            title = "缺失usage", sharedContext = "",
            members = listOf(TeamMemberSpec(null, "任务A：甲")),
            settings = settings(), budgetTokens = 8_000
        )
        val run = runner.runs.value.single()
        assertEquals(
            "预算硬停不得标「完成」（1.23.39）",
            SubAgentState.BUDGET_STOPPED,
            run.state
        )
        assertTrue("结论必须是可识别的预算提示：${run.conclusion}", run.conclusion!!.contains("预算已用尽"))
        assertTrue("估算消耗必须入账（绝不当零）：${run.budgetUsedTokens}", run.budgetUsedTokens >= 10_000)
        assertEquals("硬停后不得再发起请求", 1, client.requests.get())
        assertEquals("第一轮工具结果必须保留", 1, tool.invocations.get())
        assertTrue("摘要必须带预算状态：$digest", digest.contains("[团队预算]"))
        val used = Regex("""\[团队预算] 已用 (\d+) / 8000""").find(digest)?.groupValues?.get(1)?.toInt()
        assertTrue("摘要消耗必须是估算入账值（≥8000，绝不当零）：$digest", used != null && used >= 8_000)
    }

    /** 成员失败只退预留不记账：失败尝试不烧预算，其他成员照常完成且统计精确。 */
    @Test
    fun `failed member releases reservation without charging the failed attempt`() = runTest {
        val tool = EchoTool()
        val client = TeamClient { key, _ ->
            if (key == "任务A") throw IllegalStateException("成员A内部错误")
            listOf(StreamEvent.Completed("结论B", emptyList(), finishReason = "stop", usage = WireUsage(9_000, 500)))
        }
        val runner = runner(client, tool)
        val digest = runner.runTeam(
            title = "失败释放", sharedContext = "",
            members = listOf(TeamMemberSpec(null, "任务A：甲"), TeamMemberSpec(null, "任务B：乙")),
            settings = settings(), budgetTokens = 10_000
        )
        val runA = runner.runs.value.single { it.task.contains("任务A") }
        val runB = runner.runs.value.single { it.task.contains("任务B") }
        assertEquals(SubAgentState.ERROR, runA.state)
        assertTrue(runA.conclusion!!.contains("成员A内部错误"))
        assertEquals(SubAgentState.DONE, runB.state)
        assertEquals("结论B", runB.conclusion)
        assertTrue(digest.contains("结论B"))
        // 失败尝试未产生 usage → 只退预留不记账：团队消耗恰好等于 B 的实际 usage。
        assertTrue("失败不得烧预算：$digest", digest.contains("[团队预算] 已用 9500 / 10000 tokens（95%）"))
    }
}