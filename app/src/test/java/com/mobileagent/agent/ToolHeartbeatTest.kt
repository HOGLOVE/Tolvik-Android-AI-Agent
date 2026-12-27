package com.mobileagent.agent

import com.mobileagent.model.AppSettings
import com.mobileagent.model.PerfMode
import com.mobileagent.model.ToolPermission
import com.mobileagent.model.ToolResult
import com.mobileagent.net.WireFunctionCall
import com.mobileagent.net.WireToolCall
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 工具执行期心跳（1.23.115，看门狗误杀修复）。
 *
 * 背景：`run_team` / `spawn_agent` / `run_shell` 这类 `timeoutMs == null` 的长工具
 * 执行期间一条 [AgentEvent] 都不发，`ChatViewModel` 的看门狗只看「最后一次事件时间」，
 * 120 秒后把整条 run 连同子代理成员一起取消（表现为 `CANCELED` / 停在「调用工具中」）。
 *
 * 修法：`ToolExecutionEngine` 在工具真正执行期间按 `heartbeatIntervalMs` 周期回调
 * `onToolHeartbeat`（上层用它刷新 `lastEventAtMs[sessionId]`），工具返回即停止。
 * 心跳只刷新存活时间戳，**不产生任何 AgentEvent**。
 *
 * 这里全部走真实 `executeToolCalls` 的串行/并行两条分支，断言：
 * 1. 长工具执行期间心跳被多次回调；工具返回后不再回调
 * 2. 心跳不产生额外 AgentEvent（事件序列仍只有 ToolStart + ToolEnd）
 * 3. 并行分支的 ToolStart 在工具**开始执行前**发出（1.23.115 顺带修正）
 * 4. `heartbeatIntervalMs <= 0` 时不启用（测试用开关）；默认参数下短工具行为不变
 */
class ToolHeartbeatTest {

    /** 可配置耗时/并发性的测试工具；[onInvoke] 在工具真正进入执行时回调。 */
    private class SlowTool(
        override val name: String,
        private val delayMs: Long,
        override val parallelSafe: Boolean = false,
        private val onInvoke: () -> Unit = {}
    ) : AgentTool {
        override val description = "心跳测试工具"
        override fun properties(): JsonObject = buildJsonObject {}
        override suspend fun invoke(args: JsonObject): ToolResult {
            onInvoke()
            delay(delayMs)
            return ToolResult.ok("ok")
        }
    }

    private fun engine(store: InMemoryChatStore, tools: List<AgentTool>, heartbeatIntervalMs: Long? = null) =
        if (heartbeatIntervalMs == null) {
            ToolExecutionEngine(
                toolRegistry = ToolRegistry { listOf(BuiltinToolSource(tools)) },
                toolCallDao = store.toolCallDao,
                messageDao = store.messageDao,
                clock = { 1_000L },
                browserSiteAllowed = { false },
                parallelGate = Semaphore(4),
                database = null
            )
        } else {
            ToolExecutionEngine(
                toolRegistry = ToolRegistry { listOf(BuiltinToolSource(tools)) },
                toolCallDao = store.toolCallDao,
                messageDao = store.messageDao,
                clock = { 1_000L },
                browserSiteAllowed = { false },
                parallelGate = Semaphore(4),
                database = null,
                heartbeatIntervalMs = heartbeatIntervalMs
            )
        }

    private fun settings(tools: List<AgentTool>) = AppSettings(
        enabledTools = tools.map { it.name }.toSet(),
        toolPermission = ToolPermission.ALLOW,
        perfMode = PerfMode.FAST,
        contextWindowTokens = 16_000,
        streamEnabled = true
    )

    private fun execute(
        engine: ToolExecutionEngine,
        settings: AppSettings,
        tools: List<AgentTool>,
        events: MutableList<AgentEvent>,
        onToolHeartbeat: () -> Unit = {}
    ) = runBlocking {
        engine.executeToolCalls(
            settings = settings,
            outcome = RoundOutcome(
                content = "",
                toolCalls = tools.mapIndexed { i, t ->
                    WireToolCall(id = "call_$i", function = WireFunctionCall(name = t.name, arguments = "{}"))
                }
            ),
            assistantMessageId = 1L,
            sessionId = 7L,
            runScope = RunScope(7L),
            wireHistory = mutableListOf<HistoryItem>(),
            sessionApproved = mutableSetOf(),
            autoDenyConfirmation = false,
            readCache = ReadCache(),
            emit = { e -> events.add(e) },
            onToolHeartbeat = onToolHeartbeat
        )
    }

    @Test
    fun `串行长工具执行期间心跳多次回调且工具返回后停止`() {
        val store = InMemoryChatStore()
        val ticks = AtomicInteger(0)
        val tool = SlowTool("slow", delayMs = 200)
        val events = mutableListOf<AgentEvent>()

        execute(
            engine(store, listOf(tool), heartbeatIntervalMs = 20),
            settings(listOf(tool)),
            listOf(tool),
            events = events,
            onToolHeartbeat = { ticks.incrementAndGet() }
        )

        val after = ticks.get()
        assertTrue("长工具执行期间应多次回调心跳，实际 $after 次", after >= 3)
        // 心跳只刷新存活时间戳，不产生任何 AgentEvent：串行分支事件仍只有 ToolStart + ToolEnd
        assertEquals(2, events.size)
        assertTrue(events[0] is AgentEvent.ToolStart)
        assertTrue(events[1] is AgentEvent.ToolEnd)

        // 工具返回（executeToolCalls 返回）后定时器必须已取消，计数不再增长
        runBlocking { delay(100) }
        assertEquals("工具返回后不应再有心跳", after, ticks.get())
    }

    @Test
    fun `并行分支 ToolStart 在工具执行前发出且各工具都有心跳`() {
        val store = InMemoryChatStore()
        val ticks = AtomicInteger(0)
        val events = Collections.synchronizedList(mutableListOf<AgentEvent>())
        val sawToolStartBeforeInvoke = AtomicBoolean(false)
        val onInvoke = {
            if (events.any { it is AgentEvent.ToolStart }) sawToolStartBeforeInvoke.set(true)
        }
        val tools = listOf(
            SlowTool("p1", delayMs = 200, parallelSafe = true, onInvoke = onInvoke),
            SlowTool("p2", delayMs = 200, parallelSafe = true, onInvoke = onInvoke)
        )

        execute(
            engine(store, tools, heartbeatIntervalMs = 20),
            settings(tools),
            tools,
            events = events,
            onToolHeartbeat = { ticks.incrementAndGet() }
        )

        assertTrue("并行分支 ToolStart 必须在工具开始执行前发出", sawToolStartBeforeInvoke.get())
        // 两个工具各自的心跳定时器都在跑，200ms / 20ms 每个约 10 次，合计远多于 3
        assertTrue("两个并行工具执行期间都应回调心跳，实际 ${ticks.get()} 次", ticks.get() >= 4)
        assertEquals(2, events.count { it is AgentEvent.ToolStart })
        assertEquals(2, events.count { it is AgentEvent.ToolEnd })
    }

    @Test
    fun `心跳间隔为零时完全不回调`() {
        val store = InMemoryChatStore()
        val ticks = AtomicInteger(0)
        val tool = SlowTool("slow", delayMs = 80)
        val events = mutableListOf<AgentEvent>()

        execute(
            engine(store, listOf(tool), heartbeatIntervalMs = 0),
            settings(listOf(tool)),
            listOf(tool),
            events = events,
            onToolHeartbeat = { ticks.incrementAndGet() }
        )

        assertEquals(0, ticks.get())
        assertEquals(2, events.size)
    }

    @Test
    fun `默认心跳参数下短工具行为不变`() {
        val store = InMemoryChatStore()
        val tool = SlowTool("slow", delayMs = 30)
        val events = mutableListOf<AgentEvent>()

        // 不传 heartbeatIntervalMs（走生产默认 30s）也不传 onToolHeartbeat（默认空实现）：
        // 短工具在首个心跳到来前就返回，事件序列与旧版逐字一致。
        execute(engine(store, listOf(tool)), settings(listOf(tool)), listOf(tool), events = events)

        assertEquals(2, events.size)
        assertTrue(events[0] is AgentEvent.ToolStart)
        assertTrue(events[1] is AgentEvent.ToolEnd)
    }
}
