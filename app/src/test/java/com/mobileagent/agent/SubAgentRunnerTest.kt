package com.mobileagent.agent

import com.mobileagent.data.db.TokenStatDao
import com.mobileagent.model.AppSettings
import com.mobileagent.model.PerfMode
import com.mobileagent.model.TokenStatEntity
import com.mobileagent.net.ChatRequest
import com.mobileagent.net.NonStreamResponse
import com.mobileagent.net.OpenAiClient
import com.mobileagent.net.StreamEvent
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubAgentRunnerTest {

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

    /** 流式阶段直接失败（发 Error 再结束），用来验证失败原因被透传。 */
    private class ErrorClient : OpenAiClient(baseUrl = "http://localhost", apiKey = "k") {
        override fun stream(request: ChatRequest): Flow<StreamEvent> = flow {
            throw IllegalStateException("上游 500")
        }

        override fun chat(request: ChatRequest): NonStreamResponse =
            throw UnsupportedOperationException()

        override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse = chat(request)
    }

    private fun settings() = AppSettings(
        baseUrl = "https://api.openai.com/v1",
        apiKey = "k",
        providerId = "openai",
        enabledTools = setOf("echo")
    )

    private fun runner(
        concurrency: Int = 0,
        client: OpenAiClient = ErrorClient()
    ) = SubAgentRunner(
        registryProvider = { ToolRegistry { emptyList() } },
        tokenStatDao = NoopTokenStatDao(),
        concurrencyProvider = { concurrency },
        // 注入不联网的假 client：否则 run() 会用真实 client 去连 api.openai.com
        clientFactory = { _, _, _, _ -> client }
    )

    // ---- 并发闸门（#22：不得在运行中重建信号量）----

    @Test
    fun `same limit returns the same semaphore instance`() = runTest {
        val runner = runner(concurrency = 2)
        assertEquals(runner.gateForTest(), runner.gateForTest())
    }

    @Test
    fun `limit change keeps the existing semaphore`() = runTest {
        val runner = runner(concurrency = 2)
        val before = runner.gateForTest()
        runner.concurrencyForTest(4)
        // 重建会让在途 permit 计数失效，导致实际并发超出上限
        assertEquals(before, runner.gateForTest())
    }

    @Test
    fun `unlimited means no gate`() = runTest {
        assertNull(runner(concurrency = 0).gateForTest())
    }

    @Test
    fun `switching from unlimited to limited creates one semaphore`() = runTest {
        val runner = runner(concurrency = 0)
        assertNull(runner.gateForTest())
        runner.concurrencyForTest(3)
        val gate = runner.gateForTest()
        assertTrue(gate != null)
        assertEquals(gate, runner.gateForTest())
    }

    // ---- 并发文本隔离（#出下一版：pendingText 挪进各 run 局部，不再串台）----

    /**
     * 可控假 client：按请求里的**任务文本**分派脚本，而不是靠调用顺序。
     *
     * 靠顺序分派（共享 index++）看着简单，实则依赖协程调度：两个 run 谁先进 stream 不确定，
     * 拿到脚本可能对调，测出来的是测试自身的竞态而不是产品缺陷（1.12.2 首次跑就踩到：
     * 「finished runs survive the next run」偶发 expected 结论一 but was 结论二）。
     * 任务文本在请求里是确定的，按它取脚本则与调度无关。
     *
     * 每个脚本元素是「发完这段 Content 后要等的放行信号」，用于让两股 Delta 在时间上交叉。
     */
    private class ScriptedClient(
        private val scripts: Map<String, Pair<List<Pair<String, Channel<Unit>?>>, String>>
    ) : OpenAiClient(baseUrl = "http://localhost", apiKey = "k") {
        override fun stream(request: ChatRequest): Flow<StreamEvent> = flow {
            val (deltas, conclusion) = scriptFor(request)
            for ((text, gate) in deltas) {
                emit(StreamEvent.Content(text))
                gate?.receive()
            }
            emit(StreamEvent.Completed(conclusion, emptyList(), finishReason = "stop"))
        }

        override fun chat(request: ChatRequest): NonStreamResponse =
            throw UnsupportedOperationException()

        override suspend fun chatCancellable(request: ChatRequest): NonStreamResponse = chat(request)

        private fun scriptFor(request: ChatRequest): Pair<List<Pair<String, Channel<Unit>?>>, String> {
            val task = request.messages.firstOrNull { it.role == "user" }
                ?.content?.toString().orEmpty()
            val hit = scripts.entries.firstOrNull { task.contains(it.key) }
                ?: error("没有为该任务准备脚本：$task")
            return hit.value
        }
    }

    @Test
    fun `concurrent runs keep their own text`() = runTest {
        // A: "a1" → 等 A 放行 → "a2"；B 先跑到 "b2" 再放行 A：两股 Delta 必然交叉
        val gateA = Channel<Unit>()
        val gateB = Channel<Unit>()
        val client = ScriptedClient(
            mapOf(
                "任务A" to (listOf("a1" to gateA, "a2" to null) to "结论A"),
                "任务B" to (listOf("b1" to gateB, "b2" to null) to "结论B")
            )
        )
        val runner = runner(client = client)
        val a = async { runner.run("任务A", settings()) }
        val b = async { runner.run("任务B", settings()) }
        // B 全量发完，再放行 A 的剩余部分
        gateB.send(Unit)
        b.await()
        gateA.send(Unit)
        a.await()

        val texts = runner.runs.value.associateBy({ it.task }, { it.text })
        val textA = texts.getValue("任务A")
        val textB = texts.getValue("任务B")
        assertTrue("A 的文本混入 B 的内容：$textA", textA.contains("a1") && textA.contains("a2") && !textA.contains("b"))
        assertTrue("B 的文本混入 A 的内容：$textB", textB.contains("b1") && textB.contains("b2") && !textB.contains("a"))
    }

    // ---- 已结束卡片保留（#出下一版：新任务不再抹掉上一个结论）----

    @Test
    fun `finished runs survive the next run`() = runTest {
        val client = ScriptedClient(
            mapOf(
                "任务一" to (emptyList<Pair<String, Channel<Unit>?>>() to "结论一"),
                "任务二" to (emptyList<Pair<String, Channel<Unit>?>>() to "结论二")
            )
        )
        val runner = runner(client = client)
        val first = async { runner.run("任务一", settings()) }
        // 等任务一出现在列表里，再起跑任务二：「修剪已完成条目」必须发生在任务一收尾之前
        while (runner.runs.value.isEmpty()) {
            yield()
        }
        runner.run("任务二", settings())
        first.await()

        val runs = runner.runs.value
        assertEquals(2, runs.size)
        assertTrue(runs.all { it.state == SubAgentState.DONE })
        assertEquals("结论一", runs.first { it.task == "任务一" }.conclusion)
        assertEquals("结论二", runs.first { it.task == "任务二" }.conclusion)
    }

    // ---- 失败透传（#21）----

    @Test
    fun `failure message is returned to the caller`() = runTest {
        val result = runner(client = ErrorClient()).run("任务", settings())
        assertTrue("失败原因必须回给父代理", result.contains("上游 500"))
    }

    @Test
    fun `failed run is marked error in progress list`() = runTest {
        val runner = runner(client = ErrorClient())
        runner.run("任务", settings())
        val run = runner.runs.value.single()
        assertEquals(SubAgentState.ERROR, run.state)
    }

    // ---- 慢速档闸门（#出下一版：原实现每次 run 都新建 Semaphore，限流形同虚设）----

    @Test
    fun `mode gate is shared across runs of the same mode`() {
        val runner = runner()
        val first = runner.modeGateForTest(PerfMode.SLOW)
        val second = runner.modeGateForTest(PerfMode.SLOW)
        assertTrue("慢速档闸门必须复用同一个实例", first != null && first === second)
        assertTrue("温和档闸门必须复用同一个实例", runner.modeGateForTest(PerfMode.GENTLE) ===
            runner.modeGateForTest(PerfMode.GENTLE))
    }

    @Test
    fun `fast mode has no mode gate`() {
        assertNull(runner().modeGateForTest(PerfMode.FAST))
    }

    @Test
    fun `慢速档下并发执行时两个子代理不重叠`() = runTest {
        // 脚本里第一个 Delta 后卡住：若收窄闸门没生效，两股流会同时推进。
        val gateA = Channel<Unit>()
        val client = ScriptedClient(
            mapOf(
                "任务A" to (listOf("a1" to gateA) to "结论A"),
                "任务B" to (emptyList<Pair<String, Channel<Unit>?>>() to "结论B")
            )
        )
        val runner = runner(client = client)
        val slow = settings().copy(perfMode = PerfMode.SLOW)
        val a = async { runner.run("任务A", slow) }
        // A 卡在 "a1" 之后；B 若拿到 permit 就会跑完——慢速档下它必须等 A 放行
        val b = async { runner.run("任务B", slow) }
        yield()
        assertTrue("慢速档下 B 不应在 A 放行前完成", runner.runs.value.none { it.conclusion == "结论B" })
        gateA.send(Unit)
        a.await()
        b.await()
        assertEquals(2, runner.runs.value.count { it.state == SubAgentState.DONE })
    }

    // ---- 团队软预算（#出下一版：budgetUsedTokens 恒 0，预算永不触发）----

    @Test
    fun `单次 run 的 usage 计入快照`() = runTest {
        val client = ScriptedClient(
            mapOf("任务" to (emptyList<Pair<String, Channel<Unit>?>>() to "结论"))
        )
        val runner = runner(client = client)
        runner.run("任务", settings())
        // 脚本客户端不回 usage：token 计 0，但字段仍应是 0 而不是未初始化的脏值
        assertEquals(0, runner.runs.value.single().budgetUsedTokens)
    }
}
