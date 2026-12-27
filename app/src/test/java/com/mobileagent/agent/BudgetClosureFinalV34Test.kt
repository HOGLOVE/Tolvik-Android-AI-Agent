package com.mobileagent.agent

import com.mobileagent.data.db.TokenStatDao
import com.mobileagent.model.AppSettings
import com.mobileagent.model.Attachment
import com.mobileagent.model.SessionEntity
import com.mobileagent.model.TokenStatEntity
import com.mobileagent.model.ToolPermission
import com.mobileagent.model.ToolResult
import com.mobileagent.net.ChatRequest
import com.mobileagent.net.ModelCapabilitiesCache
import com.mobileagent.net.ModelInfo
import com.mobileagent.net.NonStreamResponse
import com.mobileagent.net.OpenAiClient
import com.mobileagent.net.StreamEvent
import com.mobileagent.net.WireFunctionCall
import com.mobileagent.net.WireMessage
import com.mobileagent.net.WireToolCall
import com.mobileagent.net.WireUsage
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 1.23.34 最终预算闭环修复（任务书 8）：
 * - 原子预留返回实际批准额度与拒绝原因；并发不超批；成员隔离；
 * - 每轮 max_tokens = min(预留批准剩余, 成员输出预算, 模型上限, 用户覆盖)；
 * - 失败/取消/重试按「是否已发送」分别释放或保守结算；usage 缺失绝不当零；
 * - 预留/结算估算覆盖系统段、工具 Schema、tool_calls、思考回灌与图片，口径统一。
 *
 * 生命周期测试直接驱动真实 [AgentRunner.run] 执行链，用记录型 [BudgetGate]
 * 精确断言 settle/release 的次数与数值（不只测单个方法返回值）。
 */
class BudgetClosureFinalV34Test {

    @Before fun setUp() = ModelCapabilitiesCache.clear()
    @After fun tearDown() = ModelCapabilitiesCache.clear()

    // ---- 8.1 原子预留：批准额度 / 拒绝原因 / 并发 / 成员隔离 ----

    /** 申请 50000 只批准 10000：结果必须带实际批准额与部分批准标记；耗尽后拒绝带原因。 */
    @Test
    fun `reserve reports granted amount and denial reasons`() {
        val ledger = TeamBudgetLedger(planTeamBudget(10_000, listOf(10), maxRounds = 4))
        val r = ledger.reserve(0, 50_000)
        assertTrue(r.granted)
        assertFalse("批准额 < 申请额必须标记部分批准", r.fullyGranted)
        assertEquals(50_000, r.requestedTokens)
        assertEquals(10_000, r.grantedTokens)
        assertEquals(10_000, ledger.teamReserved())
        // 在途预留占满成员份额 → 拒绝且原因可观测。
        val denied = ledger.reserve(0, 100)
        assertFalse(denied.granted)
        assertEquals(0, denied.grantedTokens)
        assertEquals("member_budget_exhausted", denied.denialReason)
        assertEquals("invalid_member", ledger.reserve(9, 100).denialReason)
        // 结算后额度重新可用；成员结束后拒绝原因区分。
        ledger.settle(r.id, 1_000, 500)
        assertEquals(1_500, ledger.teamUsed())
        assertEquals(0, ledger.teamReserved())
        assertTrue(ledger.reserve(0, 100).granted)
        ledger.finish(0)
        assertEquals("member_finished", ledger.reserve(0, 100).denialReason)
        // 不限预算：恒拒绝（调用方按 reservationRequired 区分），原因明确。
        val unlimited = TeamBudgetLedger(planTeamBudget(null, listOf(10), maxRounds = 4))
        assertFalse(unlimited.reservationRequired)
        assertEquals("team_budget_unlimited", unlimited.reserve(0, 100).denialReason)
    }

    /** 团队剩余被在途预留占满（成员份额仍有余）→ 拒绝原因是团队级耗尽。 */
    @Test
    fun `team exhaustion denial is distinct from member exhaustion`() {
        val ledger = TeamBudgetLedger(planTeamBudget(10_000, listOf(10, 10), maxRounds = 4))
        ledger.account(1, 9_000, 0)
        val partial = ledger.reserve(0, 5_000)
        assertTrue(partial.granted)
        assertEquals("团队只剩 1000，批准额必须收敛", 1_000, partial.grantedTokens)
        val denied = ledger.reserve(0, 100)
        assertFalse(denied.granted)
        assertEquals("team_budget_exhausted", denied.denialReason)
        assertTrue(ledger.teamExhausted())
    }

    /** 真实多线程并发：两个成员抢最后 6000 团队预算，批准总量绝不超支。 */
    @Test
    fun `concurrent members never over grant last budget`() = runTest {
        val ledger = TeamBudgetLedger(planTeamBudget(6_000, listOf(10, 10), maxRounds = 4))
        val grants = ConcurrentLinkedQueue<Int>()
        withContext(Dispatchers.Default) {
            List(24) { i ->
                launch {
                    val r = ledger.reserve(i % 2, 2_000)
                    if (r.granted) grants.add(r.grantedTokens)
                }
            }.joinAll()
        }
        val total = grants.sum()
        assertTrue("并发批准总量不得超支：$total", total <= 6_000)
        assertEquals("批准总量必须等于在途预留", total, ledger.teamReserved())
        assertTrue("单次批准不得超过申请额", grants.all { it in 1..2_000 })
        assertEquals(0, ledger.teamUsed())
    }

    /** 成员预算耗尽只影响该成员：另一成员仍能按自身份额正常预留。 */
    @Test
    fun `member exhaustion does not consume other member room`() {
        val ledger = TeamBudgetLedger(planTeamBudget(20_000, listOf(1, 100), maxRounds = 4))
        val m0 = ledger.reserve(0, 100_000)
        assertTrue(m0.granted)
        assertFalse(m0.fullyGranted)
        assertEquals(ledger.memberAllocation(0), m0.grantedTokens)
        val m1 = ledger.reserve(1, 1_000)
        assertTrue("成员 0 占满自身份额不得影响成员 1", m1.granted)
        assertTrue(m1.fullyGranted)
        assertEquals(1_000, m1.grantedTokens)
    }

    // ---- 8.2 输出限制：真实 runTeam 执行链捕获实际请求的 max_tokens ----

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

    /** 捕获每一轮实际下发的 ChatRequest（含 max_tokens），按轮次回放脚本。 */
    private class CapturingClient(
        private val script: (round: Int) -> List<StreamEvent>
    ) : OpenAiClient(baseUrl = "http://localhost", apiKey = "k") {
        val requests = mutableListOf<ChatRequest>()
        override fun stream(request: ChatRequest): Flow<StreamEvent> = flow {
            requests.add(request)
            script(requests.size - 1).forEach { emit(it) }
        }
        override fun chat(request: ChatRequest): NonStreamResponse = throw UnsupportedOperationException()
        override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse = chat(request)
    }

    private fun settings(overrides: String = "") = AppSettings(
        baseUrl = "https://api.openai.com/v1",
        apiKey = "k",
        providerId = "openai",
        model = "closure-test-model",
        enabledTools = setOf("echo"),
        toolPermission = ToolPermission.ALLOW,
        maxToolRounds = 6,
        modelCapabilityOverrides = overrides
    )

    private fun seedCapabilities(s: AppSettings, window: Int, maxOutput: Int) {
        val scope = ModelCapabilitiesCache.scope(s.apiPath, s.apiKey, s.extraHeaders, s.providerId)
        ModelCapabilitiesCache.put(
            s.baseUrl,
            listOf(ModelInfo(id = s.model, contextWindow = window, maxOutputTokens = maxOutput)),
            scope = scope
        )
    }

    private fun teamRunner(
        client: OpenAiClient,
        tool: EchoTool,
        configuredBudget: Int = 1_000_000
    ) = SubAgentRunner(
        registryProvider = { ToolRegistry { listOf(BuiltinToolSource(listOf(tool))) } },
        tokenStatDao = NoopTokenStatDao(),
        // configured 为有限大值时，resolveBudget 会取 min(configured, requested)，
        // 各用例传入的 budgetTokens 才能生效；不能用 0（新版 0 = 真不限，忽略 requested）。
        // 只测输出预算维度的用例显式传 configuredBudget = 0，保持团队预算不限。
        budgetProvider = { configuredBudget },
        clientFactory = { _, _, _, _ -> client }
    )

    private fun doneRound(usage: WireUsage? = WireUsage(100, 50)) =
        listOf(StreamEvent.Completed("完成", emptyList(), finishReason = "stop", usage = usage))

    /** 成员剩余输出预算（300）< 模型上限（未知）→ max_tokens 必须是 300。 */
    @Test
    fun `max tokens capped by remaining agent output budget`() = runTest {
        val client = CapturingClient { doneRound() }
        val runner = teamRunner(client, EchoTool(), configuredBudget = 0)
        runner.runTeam(
            title = "输出上限", sharedContext = "",
            members = listOf(TeamMemberSpec(null, "任务A：甲")),
            settings = settings(), subtaskOutputTokens = 300
        )
        assertEquals(1, client.requests.size)
        assertEquals("剩余输出预算必须成为请求侧硬上限", 300, client.requests.single().maxTokens)
    }

    /** 模型 maxOutputTokens（128）< 成员剩余输出预算（300）→ max_tokens 必须是 128。 */
    @Test
    fun `max tokens capped by model max output`() = runTest {
        val s = settings()
        seedCapabilities(s, window = 100_000, maxOutput = 128)
        val client = CapturingClient { doneRound() }
        val runner = teamRunner(client, EchoTool(), configuredBudget = 0)
        runner.runTeam(
            title = "模型上限", sharedContext = "",
            members = listOf(TeamMemberSpec(null, "任务A：甲")),
            settings = s, subtaskOutputTokens = 300
        )
        assertEquals(128, client.requests.single().maxTokens)
    }

    /** 用户覆盖上限（64）< Provider 元数据（4096）→ 用户设置优先，max_tokens=64。 */
    @Test
    fun `user override output limit wins over provider metadata`() = runTest {
        val s = settings(overrides = """{"closure-test-model":{"max_output_tokens":64}}""")
        seedCapabilities(s, window = 100_000, maxOutput = 4_096)
        val client = CapturingClient { doneRound() }
        val runner = teamRunner(client, EchoTool(), configuredBudget = 0)
        runner.runTeam(
            title = "用户覆盖", sharedContext = "",
            members = listOf(TeamMemberSpec(null, "任务A：甲")),
            settings = s, subtaskOutputTokens = 300
        )
        assertEquals("用户输出限制必须经统一元数据解析生效", 64, client.requests.single().maxTokens)
    }

    /** 预留部分批准：max_tokens 按实际批准额度收敛，绝不按原计划输出发送。 */
    @Test
    fun `partial reservation shrinks output cap`() = runTest {
        val client = CapturingClient { doneRound() }
        val runner = teamRunner(client, EchoTool())
        runner.runTeam(
            title = "部分批准", sharedContext = "",
            members = listOf(TeamMemberSpec(null, "任务A：甲")),
            settings = settings(), budgetTokens = 8_000, subtaskOutputTokens = 8_000
        )
        val cap = client.requests.single().maxTokens
        assertNotNull("团队有限预算必须下发 max_tokens", cap)
        assertTrue("批准额度 8000 内的输出上限：$cap", cap!! in MIN_ROUND_OUTPUT_TOKENS..7_999)
        assertTrue("输入估算 > 0，输出上限必须小于原计划 8000：$cap", cap < 8_000)
    }

    /**
     * 预算连成员一轮的固定开销都不够：派发前预检直接拒绝（1.23.39）。
     *
     * 旧实现会先启动成员、再在预留时发现批准额度不足，成员各自插一条提示并标「完成」；
     * 现在更早拦截：一个成员都不启动，返回可执行的拒绝原因。
     */
    @Test
    fun `grant below minimum is rejected before dispatch`() = runTest {
        val client = CapturingClient { doneRound() }
        val runner = teamRunner(client, EchoTool())
        val bigTask = "任务A：" + "x".repeat(30_000)
        val text = runner.runTeam(
            title = "最小请求", sharedContext = "",
            members = listOf(TeamMemberSpec(null, bigTask)),
            settings = settings(), budgetTokens = 1_200, subtaskOutputTokens = 1_000
        )
        assertEquals("额度不足不得发起必然超预算的请求", 0, client.requests.size)
        assertTrue("必须明确告知未派发：$text", text.startsWith(TEAM_PREFLIGHT_REJECT_PREFIX))
        assertTrue("必须给出每成员最小开销：$text", text.contains("至少需要"))
        assertTrue("预检拒绝不得创建成员 run", runner.runs.value.isEmpty())
    }

    /**
     * 预留门只批准极小额度（连输入估算都覆盖不了）：不发请求、落可识别提示、
     * 并通过 [RunLimits.onBudgetStop] 回传原因（1.23.39）。
     *
     * 预检正常时不会走到这条分支；但并发抢占或估算偏差仍可能让批准额度低于最小请求，
     * 因此保留底层兜底并断言回调确实触发。
     */
    @Test
    fun `grant below minimum stops and reports budget stop`() = runTest {
        val client = CapturingClient { doneRound() }
        val h = DirectHarness(client)
        val stops = mutableListOf<String>()
        val tinyGate = object : BudgetGate {
            override fun tryAcquire(estimatedTokens: Int) =
                BudgetReservation(id = 1L, requestedTokens = estimatedTokens, grantedTokens = 1)
            override fun settle(reservationId: Long, promptTokens: Int, completionTokens: Int, estimated: Boolean) = Unit
            override fun release(reservationId: Long) = Unit
            override fun reservedInFlight(): Int = 0
        }
        h.runner.run(
            h.newSession(), "任务：闭环", settings(), null,
            runLimits = RunLimits(budgetGate = tinyGate, onBudgetStop = { stops.add(it) })
        ).collect { }
        assertEquals("额度不足不得发起必然超预算的请求", 0, client.requests.size)
        assertEquals("预算硬停必须回调一次", 1, stops.size)
        assertTrue("提示必须可识别：${stops.single()}", stops.single().contains("不足以支撑最小合理请求"))
    }

    // ---- 8.3 生命周期：真实 AgentRunner.run + 记录型 BudgetGate ----

    /** 记录型预留门：包一层真实账本，精确记录 settle/release 调用。 */
    private class RecordingGate(val ledger: TeamBudgetLedger) : BudgetGate {
        val settles = mutableListOf<Triple<Int, Int, Boolean>>()
        val releases = mutableListOf<Long>()
        override fun tryAcquire(estimatedTokens: Int): BudgetReservation = ledger.reserve(0, estimatedTokens)
        override fun settle(reservationId: Long, promptTokens: Int, completionTokens: Int, estimated: Boolean) {
            settles.add(Triple(promptTokens, completionTokens, estimated))
            ledger.settle(reservationId, promptTokens, completionTokens, estimated)
        }
        override fun release(reservationId: Long) {
            releases.add(reservationId)
            ledger.release(reservationId)
        }
        override fun reservedInFlight(): Int = ledger.teamReserved()
    }

    /** 直连执行链夹具：runner 与内存 store 同源，会话 id 真实可查。 */
    private class DirectHarness(client: OpenAiClient) {
        val store = InMemoryChatStore()
        val runner = AgentRunner(
            store.sessionDao, store.messageDao, store.toolCallDao,
            ToolRegistry { listOf(BuiltinToolSource(listOf(EchoTool()))) },
            NoopTokenStatDao(),
            clientFactory = { _, _, _, _ -> client }
        )
        suspend fun newSession(): Long =
            store.sessionDao.insert(SessionEntity(title = "t", createdAt = 0, updatedAt = 0))
    }

    private suspend fun runOnce(h: DirectHarness, gate: RecordingGate) {
        h.runner.run(h.newSession(), "任务：闭环", settings(), null, runLimits = RunLimits(budgetGate = gate))
            .collect { }
    }

    private fun ledger() = TeamBudgetLedger(planTeamBudget(100_000, listOf(10), maxRounds = 4))

    /** 成功且返回 usage：按真实值结算，不标记估算。 */
    @Test
    fun `success with usage settles actual values`() = runTest {
        val client = CapturingClient { doneRound(WireUsage(1_234, 567)) }
        val gate = RecordingGate(ledger())
        runOnce(DirectHarness(client), gate)
        assertEquals(1, gate.settles.size)
        assertEquals(Triple(1_234, 567, false), gate.settles.single())
        assertTrue(gate.releases.isEmpty())
        assertEquals(1_801, gate.ledger.teamUsed())
        assertEquals("结算后不得留下在途预留", 0, gate.ledger.teamReserved())
    }

    /** 成功但无 usage：保守估算结算，绝不当零。 */
    @Test
    fun `success without usage settles conservative estimate`() = runTest {
        val client = CapturingClient {
            listOf(StreamEvent.Completed("z".repeat(3_000), emptyList(), finishReason = "stop", usage = null))
        }
        val gate = RecordingGate(ledger())
        runOnce(DirectHarness(client), gate)
        val (prompt, completion, estimated) = gate.settles.single()
        assertTrue("prompt 估算必须 > 0", prompt > 0)
        assertTrue("3000 字符输出 ≈ 1000 tokens：$completion", completion >= 1_000)
        assertTrue(estimated)
        assertTrue(gate.ledger.teamUsed() > 0)
    }

    /** 请求未发送即失败（构建/逻辑错误）：释放全部预留，不记账。 */
    @Test
    fun `pre send failure releases full reservation`() = runTest {
        val client = object : OpenAiClient(baseUrl = "http://localhost", apiKey = "k") {
            override fun stream(request: ChatRequest): Flow<StreamEvent> = flow {
                throw IllegalStateException("发送前内部错误")
            }
            override fun chat(request: ChatRequest): NonStreamResponse = throw UnsupportedOperationException()
            override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse = chat(request)
        }
        val gate = RecordingGate(ledger())
        runOnce(DirectHarness(client), gate)
        assertEquals(1, gate.releases.size)
        assertTrue("未发送不得记账", gate.settles.isEmpty())
        assertEquals(0, gate.ledger.teamUsed())
        assertEquals(0, gate.ledger.teamReserved())
    }

    /**
     * 请求已发送后网络中断：每次已发送尝试独立保守结算，绝不当零。
     * 流式中断分类后：无增量的首发中断自动重试；已收到正文增量后不再重试（避免重复输出）。
     */
    @Test
    fun `network failure after send settles conservative estimate per attempt`() = runTest {
        val client = object : OpenAiClient(baseUrl = "http://localhost", apiKey = "k") {
            val attempts = AtomicInteger()
            override fun stream(request: ChatRequest): Flow<StreamEvent> = flow {
                // 首次无增量 → 自动重试一次；第二次已有正文增量 → 不再重试，按已收内容结算。
                if (attempts.incrementAndGet() == 1) throw IOException("connection reset")
                emit(StreamEvent.Content("x".repeat(3_000)))
                throw IOException("connection reset")
            }
            override fun chat(request: ChatRequest): NonStreamResponse = throw UnsupportedOperationException()
            override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse = chat(request)
        }
        val gate = RecordingGate(ledger())
        runOnce(DirectHarness(client), gate)
        assertEquals(2, client.attempts.get())
        val (prompt, completion, estimated) = gate.settles.single()
        assertTrue("已发送尝试的输入估算必须入账", prompt > 0)
        assertTrue("第二次尝试 3000 字符 ≈ 1000 tokens：$completion", completion >= 1_000)
        assertTrue(estimated)
        assertTrue("失败结算后不得留下在途预留", gate.ledger.teamReserved() == 0)
        assertTrue(gate.releases.isEmpty())
    }

    /** 重试后成功：失败尝试的消耗累加进结算，不因成功而清空。 */
    @Test
    fun `retry then success accumulates failed attempt consumption`() = runTest {
        val client = object : OpenAiClient(baseUrl = "http://localhost", apiKey = "k") {
            val attempts = AtomicInteger()
            override fun stream(request: ChatRequest): Flow<StreamEvent> = flow {
                if (attempts.getAndIncrement() == 0) throw IOException("transient reset")
                emit(StreamEvent.Completed("ok", emptyList(), finishReason = "stop", usage = WireUsage(100, 50)))
            }
            override fun chat(request: ChatRequest): NonStreamResponse = throw UnsupportedOperationException()
            override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse = chat(request)
        }
        val gate = RecordingGate(ledger())
        runOnce(DirectHarness(client), gate)
        assertEquals(2, client.attempts.get())
        val (prompt, completion, estimated) = gate.settles.single()
        assertTrue("结算 = 真实 usage + 失败尝试估算：$prompt", prompt > 100)
        assertEquals(50, completion)
        assertTrue("含估算成分必须标记", estimated)
        assertEquals(prompt + completion, gate.ledger.teamUsed())
    }

    /** 流式中途取消：按已收到正文 + 在途输入估算保守结算，不释放吞掉消耗。 */
    @Test
    fun `mid stream cancellation settles received content`() = runTest {
        val started = CompletableDeferred<Unit>()
        val client = object : OpenAiClient(baseUrl = "http://localhost", apiKey = "k") {
            override fun stream(request: ChatRequest): Flow<StreamEvent> = flow {
                emit(StreamEvent.Content("y".repeat(900)))
                started.complete(Unit)
                awaitCancellation()
            }
            override fun chat(request: ChatRequest): NonStreamResponse = throw UnsupportedOperationException()
            override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse = chat(request)
        }
        val gate = RecordingGate(ledger())
        val h = DirectHarness(client)
        val job = launch {
            h.runner.run(h.newSession(), "任务：取消", settings(), null, runLimits = RunLimits(budgetGate = gate))
                .collect { }
        }
        started.await()
        job.cancel()
        job.join()
        val (prompt, completion, estimated) = gate.settles.single()
        assertTrue("在途输入估算必须入账", prompt > 0)
        assertTrue("已收到 900 字符 ≈ 300 tokens：$completion", completion >= 300)
        assertTrue(estimated)
        assertTrue("取消不得把已烧 token 退回预算池", gate.ledger.teamUsed() > 0)
        assertEquals(0, gate.ledger.teamReserved())
        assertTrue(gate.releases.isEmpty())
    }

    /** 取消发生在发送前：释放预留，不记账。 */
    @Test
    fun `cancellation before send releases reservation`() = runTest {
        val gate = RecordingGate(ledger())
        val h = DirectHarness(CapturingClient { doneRound() })
        val job = launch {
            h.runner.run(h.newSession(), "任务：未发送取消", settings(), null, runLimits = RunLimits(budgetGate = gate))
                .collect { }
        }
        job.cancel()
        job.join()
        assertTrue("发送前取消必须释放或零结算", gate.settles.all { it.first == 0 && it.second == 0 } || gate.settles.isEmpty())
        assertEquals(0, gate.ledger.teamUsed())
        assertEquals(0, gate.ledger.teamReserved())
    }

    // ---- 8.4 估算口径：预留/结算覆盖全部请求内容 ----

    /** 历史估算计入 tool_calls 参数、思考回灌与图片；与 RequestBudget 同一口径。 */
    @Test
    fun `history estimate covers tool calls reasoning and images with unified caliber`() {
        val content = JsonPrimitive("x".repeat(300))
        val plain = HistoryItem(WireMessage(role = "assistant", content = content))
        val withExtras = HistoryItem(
            WireMessage(
                role = "assistant",
                content = content,
                reasoningContent = "r".repeat(300),
                toolCalls = listOf(
                    WireToolCall(id = "call_1", function = WireFunctionCall("echo", "{\"q\":\"" + "a".repeat(300) + "\"}"))
                )
            )
        )
        assertTrue(
            "tool_calls 与思考回灌必须计入预留估算",
            estimateWireHistoryTokens(listOf(withExtras)) > estimateWireHistoryTokens(listOf(plain))
        )
        // 与预检共用同一字符→token 函数（2.5 字符/token）。
        assertEquals(
            RequestBudget.estimateInputTokensFromChars(content.toString().length.toLong(), 0),
            estimateWireHistoryTokens(listOf(plain))
        )
        // 图片按每张 IMAGE_TOKEN_ESTIMATE 计，不把 base64 当文本。
        val image = Attachment("/x.png", "x.png", "image/png", Attachment.KIND_IMAGE)
        val withImage = HistoryItem(WireMessage(role = "user", content = JsonPrimitive("看图")), images = listOf(image))
        val noImage = HistoryItem(WireMessage(role = "user", content = JsonPrimitive("看图")))
        assertEquals(
            RequestBudget.IMAGE_TOKEN_ESTIMATE,
            estimateWireHistoryTokens(listOf(withImage)) - estimateWireHistoryTokens(listOf(noImage))
        )
        // 轮级估算 = 历史 + 系统段 + 工具 Schema，同一口径相加。
        assertEquals(
            estimateWireHistoryTokens(listOf(plain)) + RequestBudget.estimateInputTokensFromChars(9_000L, 0),
            estimateRoundInputTokens(listOf(plain), systemChars = 3_000, schemaChars = 6_000)
        )
    }

    /** 预检输出预留按实际下发的 max_tokens 收敛；小窗口模型不被默认预留误拒。 */
    @Test
    fun `precheck output reserve follows effective max tokens and half window`() {
        val request = ChatRequest(
            model = "m",
            messages = listOf(WireMessage("user", JsonPrimitive("hi"))),
            maxTokens = 500
        )
        val estimate = RequestBudget.estimate(request, 100_000, maxOutputTokens = 500, fallbackOutputReserve = 65_536)
        assertEquals("输出预留必须与实际 max_tokens 同口径", 500, estimate.reservedOutputTokens)
        assertFalse(estimate.exceeds)
        val smallWindowReserve = RequestBudget.effectiveOutputReserve(4_096, null, 65_536)
        assertTrue("小窗口预留不得超过半窗：$smallWindowReserve", smallWindowReserve <= 2_048)
    }
}