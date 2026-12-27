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
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 1.23.34 团队任务预算（任务书 3.5 / 测试场景 17–23 + 工具调用/输出预算维度）。
 * 分配与记账走真实 [planTeamBudget] / [TeamBudgetLedger]；
 * 耗尽/失败/统计走真实 [SubAgentRunner.runTeam] → [AgentRunner.run] 执行链。
 */
class TeamTaskBudgetV34Test {

    @Before fun setUp() = ModelCapabilitiesCache.clear()
    @After fun tearDown() = ModelCapabilitiesCache.clear()

    // ---- 纯分配/记账（场景 17 的公式侧 + 兼容项 9 的不变式侧）----

    /** 场景 17：份额总和 ≤ 团队总预算；需求权重比例分配；保底地板。 */
    @Test
    fun `allocation respects total and weights`() {
        val plan = planTeamBudget(100_000, listOf(100, 300), maxRounds = 5)
        assertEquals(100_000, plan.totalTokens)
        // 地板 2000×2，剩余 96000 按 1:3 → 26000 / 74000
        assertEquals(26_000, plan.subtasks[0].tokenBudget)
        assertEquals(74_000, plan.subtasks[1].tokenBudget)
        assertTrue(plan.allocatedTokens <= plan.totalTokens!!)
        assertEquals(5, plan.subtasks[0].maxRounds)
        // 输出预算自动派生为份额的 1/4。
        assertEquals(6_500, plan.subtasks[0].outputTokenBudget)
        assertEquals(18_500, plan.subtasks[1].outputTokenBudget)
    }

    /** 总额很小时按均分封顶，不超分；不限时份额全 0（旧行为）。 */
    @Test
    fun `tiny total splits evenly and unlimited keeps legacy behavior`() {
        val tiny = planTeamBudget(3_000, listOf(10, 20, 30), maxRounds = 4)
        assertEquals(listOf(1_000, 1_000, 1_000), tiny.subtasks.map { it.tokenBudget })
        assertTrue(tiny.allocatedTokens <= 3_000)

        val unlimited = planTeamBudget(null, listOf(10, 20), maxRounds = 4)
        assertEquals(listOf(0, 0), unlimited.subtasks.map { it.tokenBudget })
        assertEquals(listOf(0, 0), unlimited.subtasks.map { it.outputTokenBudget })
        assertEquals(listOf(0, 0), unlimited.subtasks.map { it.maxToolCalls })
    }

    /** 超长任务文本不把预算全吸走（权重上限）；显式工具/输出预算原样传递。 */
    @Test
    fun `weight cap and explicit dimension budgets`() {
        val plan = planTeamBudget(100_000, listOf(1, 1_000_000), maxRounds = 3, requestedToolCallBudget = 7, requestedOutputBudget = 999)
        val a = plan.subtasks[0].tokenBudget
        val b = plan.subtasks[1].tokenBudget
        assertTrue("权重封顶后长短任务差距受限：$a vs $b", b < a * 100)
        assertTrue(plan.allocatedTokens <= 100_000)
        assertEquals(listOf(7, 7), plan.subtasks.map { it.maxToolCalls })
        assertEquals(listOf(999, 999), plan.subtasks.map { it.outputTokenBudget })
    }

    /** 场景 18（记账侧）：成员隔离记账；消耗单调只增——重试再记账不清零。 */
    @Test
    fun `ledger isolates members and accounting is monotonic`() {
        val ledger = TeamBudgetLedger(planTeamBudget(30_000, listOf(10, 10), maxRounds = 4))
        ledger.account(0, 100, 50)
        ledger.account(1, 200, 0)
        assertEquals(150, ledger.memberUsed(0))
        assertEquals(200, ledger.memberUsed(1))
        assertEquals(350, ledger.teamUsed())
        // 模拟重试：同一成员再次消耗 → 累加，绝不覆盖/清零（兼容项 9）。
        ledger.account(0, 100, 50)
        assertEquals(300, ledger.memberUsed(0))
        assertEquals(500, ledger.teamUsed())
        // 非法输入忽略，不产生负消耗。
        ledger.account(0, -100, -100)
        ledger.account(99, 100, 100)
        assertEquals(300, ledger.memberUsed(0))
        assertEquals(100, ledger.memberOutputUsed(0))
    }

    /** 场景 17 续：成员结束回收未用份额给活跃成员；幂等；已消耗部分不回池。 */
    @Test
    fun `finish reclaims unused share idempotently`() {
        val ledger = TeamBudgetLedger(planTeamBudget(30_000, listOf(10, 10), maxRounds = 4))
        assertEquals(15_000, ledger.memberAllocation(0))
        ledger.account(0, 5_000, 0)
        ledger.finish(0)
        // 回收 10000 → 成员 1 有效份额 25000；已烧的 5000 不回池。
        assertEquals(25_000, ledger.memberAllocation(1))
        assertEquals(5_000, ledger.teamUsed())
        ledger.finish(0)
        assertEquals("重复 finish 不得重复回收", 25_000, ledger.memberAllocation(1))
        ledger.finish(1)
        assertEquals(5_000, ledger.teamUsed())
    }

    /** 耗尽阈值：80% 软收尾、100% 硬停，子任务与团队两级独立判定。 */
    @Test
    fun `wrap up and exhaustion thresholds at both levels`() {
        val ledger = TeamBudgetLedger(planTeamBudget(10_000, listOf(10), maxRounds = 4))
        assertFalse(ledger.shouldWrapUpMember(0))
        ledger.account(0, 8_000, 0)
        assertTrue(ledger.shouldWrapUpMember(0))
        assertFalse(ledger.memberExhausted(0))
        assertFalse(ledger.teamExhausted())
        ledger.account(0, 2_000, 0)
        assertTrue(ledger.memberExhausted(0))
        assertTrue(ledger.teamExhausted())
        assertEquals(0, ledger.teamRemaining())
        // 统计行只含数值，不含任务文本。
        assertTrue(ledger.statsLine().contains("team_used=10000"))
    }

    /** 并发记账不丢数：多线程同时 account，总量精确。 */
    @Test
    fun `concurrent accounting loses nothing`() = runTest {
        val ledger = TeamBudgetLedger(planTeamBudget(null, listOf(1, 1), maxRounds = 0))
        val jobs = List(50) { worker ->
            launch { repeat(100) { ledger.account(worker % 2, 1, 1) } }
        }
        jobs.joinAll()
        assertEquals(10_000, ledger.teamUsed())
        assertEquals(5_000, ledger.memberUsed(0))
        assertEquals(5_000, ledger.memberUsed(1))
    }

    // ---- 真实 runTeam 执行链（场景 18–23）----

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

    /** 按任务文本分派脚本（与调度无关）；每个任务独立轮次计数。 */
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
        // 自定义模型 id：无目录/缓存元数据 → 团队预算不被模型窗口封顶，公式可精确断言。
        model = "team-test-model",
        enabledTools = setOf("echo"),
        toolPermission = ToolPermission.ALLOW,
        maxToolRounds = 6
    )

    private fun runner(client: OpenAiClient, tool: EchoTool, configuredBudget: Int = 1_000_000) = SubAgentRunner(
        registryProvider = { ToolRegistry { listOf(BuiltinToolSource(listOf(tool))) } },
        tokenStatDao = NoopTokenStatDao(),
        // configured 为有限大值时，resolveBudget 会取 min(configured, requested)，
        // 各用例传入的 budgetTokens 才能生效；不能用 0（新版 0 = 真不限，忽略 requested）。
        // 只测工具/输出预算维度的用例显式传 configuredBudget = 0，保持团队预算不限。
        budgetProvider = { configuredBudget },
        clientFactory = { _, _, _, _ -> client }
    )

    private fun call(id: String, q: String) =
        WireToolCall(id = id, function = WireFunctionCall(name = "echo", arguments = "{\"q\":\"$q\"}"))

    private suspend fun awaitFinished(runner: SubAgentRunner, key: String) {
        var guard = 0
        while (runner.runs.value.none { it.task.contains(key) && it.state != SubAgentState.RUNNING }) {
            yield()
            if (guard++ > 200_000) error("$key 迟迟未结束")
        }
    }

    /** 场景 19：子任务份额耗尽 → 该成员硬停并落可识别提示；另一成员不受影响。 */
    @Test
    fun `member exhaustion stops only that member with identifiable notice`() = runTest {
        val gateB = Channel<Unit>()
        val tool = EchoTool()
        val client = TeamClient { key, round ->
            when (key) {
                "任务A" -> listOf(
                    StreamEvent.Completed("", listOf(call("a$round", "q$round")), finishReason = "tool_calls", usage = WireUsage(15_000, 1_000))
                )
                else -> {
                    gateB.receive()
                    listOf(StreamEvent.Completed("结论B", emptyList(), finishReason = "stop", usage = WireUsage(100, 50)))
                }
            }
        }
        val runner = runner(client, tool)
        val team = async {
            runner.runTeam(
                title = "预算测试", sharedContext = "",
                members = listOf(TeamMemberSpec(null, "任务A：统计"), TeamMemberSpec(null, "任务B：汇总")),
                settings = settings(), budgetTokens = 30_000
            )
        }
        // A 第一轮烧 16000 > 份额 15000 → 第二轮开始前硬停；B 卡在闸门上等 A 先结束，
        // 避免 B 提前回收份额改变 A 的有效分配（测的是子任务耗尽，不是回收）。
        awaitFinished(runner, "任务A")
        gateB.send(Unit)
        val digest = team.await()

        val runA = runner.runs.value.single { it.task.contains("任务A") }
        val runB = runner.runs.value.single { it.task.contains("任务B") }
        assertEquals(
            "1.23.39：预算硬停的成员不再标「完成」，否则用户会以为任务做完了",
            SubAgentState.BUDGET_STOPPED,
            runA.state
        )
        assertTrue("A 的结论必须是可识别的预算提示：${runA.conclusion}", runA.conclusion!!.contains("子任务 token 预算已用尽"))
        assertEquals(16_000, runA.budgetUsedTokens)
        assertEquals(SubAgentState.DONE, runB.state)
        assertEquals("结论B", runB.conclusion)
        assertTrue("B 的产出必须进摘要", digest.contains("结论B"))
        // A 只执行了第一轮的工具调用；硬停后不再发起请求。
        assertEquals(1, tool.invocations.get())
    }

    /** 场景 20：团队总预算耗尽 → 成员不再发起新请求；摘要带预算状态行。 */
    @Test
    fun `team exhaustion stops all members and digest reports budget`() = runTest {
        val tool = EchoTool()
        // 任一成员第一轮就烧满团队总额 8000：此后无论哪个成员在哪一轮开始前检查，
        // teamExhausted 必然成立 → 硬停（先跑的成员烧满即停，后跑的成员一次请求都不发）。
        val client = TeamClient { key, round ->
            listOf(StreamEvent.Completed("", listOf(call("$key$round", "q$round")), finishReason = "tool_calls", usage = WireUsage(7_500, 500)))
        }
        val runner = runner(client, tool)
        val digest = runner.runTeam(
            title = "团队耗尽", sharedContext = "",
            members = listOf(TeamMemberSpec(null, "任务A：甲"), TeamMemberSpec(null, "任务B：乙")),
            settings = settings(), budgetTokens = 8_000
        )
        runner.runs.value.forEach { run ->
            assertEquals(
                "团队预算耗尽时成员必须标「预算停止」而不是「完成」（1.23.39）",
                SubAgentState.BUDGET_STOPPED,
                run.state
            )
            assertTrue("每个成员都要落团队预算提示：${run.conclusion}", run.conclusion!!.contains("团队 token 预算已用尽"))
        }
        assertTrue("摘要必须带预算状态与「已用尽」：$digest", digest.contains("[团队预算] 已用 8000 / 8000 tokens（100%"))
        assertTrue("摘要必须明确告知不要再重派：$digest", digest.contains("已用尽") && digest.contains("不要重试"))
        // 只有先跑的成员执行了一次工具调用；预算耗尽后不得再烧。
        assertEquals(1, tool.invocations.get())
    }

    /** 场景 22：单成员失败不拖垮团队——失败原因保留，其他成员产出完整。 */
    @Test
    fun `single member failure preserves reason and other results`() = runTest {
        val tool = EchoTool()
        val client = TeamClient { key, _ ->
            if (key == "任务A") throw IllegalStateException("成员A内部错误")
            listOf(StreamEvent.Completed("结论B", emptyList(), finishReason = "stop"))
        }
        val runner = runner(client, tool)
        val digest = runner.runTeam(
            title = "失败恢复", sharedContext = "",
            members = listOf(TeamMemberSpec(null, "任务A：甲"), TeamMemberSpec(null, "任务B：乙")),
            settings = settings(), budgetTokens = 30_000
        )
        val runA = runner.runs.value.single { it.task.contains("任务A") }
        val runB = runner.runs.value.single { it.task.contains("任务B") }
        assertEquals(SubAgentState.ERROR, runA.state)
        assertTrue(runA.conclusion!!.contains("成员A内部错误"))
        assertEquals(SubAgentState.DONE, runB.state)
        assertEquals("结论B", runB.conclusion)
        assertTrue("失败原因要进摘要", digest.contains("成员A内部错误"))
        assertTrue("成功成员的结论不能丢", digest.contains("结论B"))
    }

    /** 场景 23：统计准确——摘要与卡片的已用 tokens 等于各轮 usage 之和。 */
    @Test
    fun `budget stats match actual usage exactly`() = runTest {
        val tool = EchoTool()
        val client = TeamClient { key, _ ->
            val usage = if (key == "任务A") WireUsage(5_000, 1_000) else WireUsage(1_000, 500)
            listOf(StreamEvent.Completed("结论$key", emptyList(), finishReason = "stop", usage = usage))
        }
        val runner = runner(client, tool)
        val digest = runner.runTeam(
            title = "统计", sharedContext = "",
            members = listOf(TeamMemberSpec(null, "任务A：甲"), TeamMemberSpec(null, "任务B：乙")),
            settings = settings(), budgetTokens = 8_000
        )
        assertEquals(6_000, runner.runs.value.single { it.task.contains("任务A") }.budgetUsedTokens)
        assertEquals(1_500, runner.runs.value.single { it.task.contains("任务B") }.budgetUsedTokens)
        // 7500 / 8000 = 93% ≥ 80% → 摘要带精确预算行。
        assertTrue("预算行必须精确：$digest", digest.contains("[团队预算] 已用 7500 / 8000 tokens（93%）"))
    }

    /** 工具调用预算：超出前给一次收尾机会，仍超则硬停；已执行次数不超上限。 */
    @Test
    fun `subtask tool call budget enforces limit with one wrap up chance`() = runTest {
        val tool = EchoTool()
        val client = TeamClient { _, round ->
            listOf(
                StreamEvent.Completed(
                    "", listOf(call("c${round}a", "q${round}a"), call("c${round}b", "q${round}b")),
                    finishReason = "tool_calls"
                )
            )
        }
        val runner = runner(client, tool, configuredBudget = 0)
        runner.runTeam(
            title = "工具预算", sharedContext = "",
            members = listOf(TeamMemberSpec(null, "任务A：甲")),
            settings = settings(), subtaskMaxToolCalls = 2
        )
        val run = runner.runs.value.single()
        assertEquals(SubAgentState.DONE, run.state)
        assertTrue("结论必须是工具预算提示：${run.conclusion}", run.conclusion!!.contains("工具调用预算已用尽"))
        assertEquals("实际执行不得超过预算", 2, tool.invocations.get())
        // 第一轮执行 + 第二轮被拦截前给一次收尾请求 + 收尾后仍超 → 硬停：共 3 次请求。
        assertEquals(3, client.requests.get())
    }

    /** 输出预算：先软收尾一次，仍继续烧输出则硬停并落可识别提示。 */
    @Test
    fun `subtask output budget wraps up then hard stops`() = runTest {
        val tool = EchoTool()
        val client = TeamClient { _, round ->
            listOf(
                StreamEvent.Completed("", listOf(call("c$round", "q$round")), finishReason = "tool_calls", usage = WireUsage(100, 60))
            )
        }
        val runner = runner(client, tool, configuredBudget = 0)
        runner.runTeam(
            title = "输出预算", sharedContext = "",
            members = listOf(TeamMemberSpec(null, "任务A：甲")),
            settings = settings(), subtaskOutputTokens = 50
        )
        val run = runner.runs.value.single()
        assertEquals(SubAgentState.DONE, run.state)
        assertTrue("结论必须是输出预算提示：${run.conclusion}", run.conclusion!!.contains("输出预算已用尽"))
        assertEquals("软收尾一次后即硬停", 2, client.requests.get())
    }
}