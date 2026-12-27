package com.mobileagent.agent

import com.mobileagent.model.ThinkingLevel
import com.mobileagent.net.RequestTracer
import java.io.IOException
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 最终请求参数一致性测试（1.23.32 任务三）。
 *
 * 全部断言针对 [com.mobileagent.net.OpenAiClient] 实际收到的 [com.mobileagent.net.ChatRequest]，
 * 即「最终构造的请求数据」，而非配置对象或中间 DTO。
 */
class RequestParamsConsistencyTest {

    @Before
    fun setUp() {
        RequestTracer.clear()
    }

    private suspend fun capturedRequests(
        settings: com.mobileagent.model.AppSettings,
        rounds: List<ScriptedRound>,
        text: String = "hello"
    ): Pair<ScriptedClient, List<com.mobileagent.net.ChatRequest>> {
        val client = ScriptedClient(rounds)
        val runner = fixtureRunner(client = client)
        runner.run(1L, text, settings, personaPrompt = null).toList()
        return client to client.requests
    }

    @Test
    fun `temperature 设置正确传递`() = runTest {
        val (_, requests) = capturedRequests(
            fixtureSettings(temperature = 0.3),
            listOf(ScriptedRound("ok"))
        )
        assertEquals(0.3, requests.single().temperature!!, 0.0)
    }

    @Test
    fun `锁参模型族省略 temperature`() = runTest {
        val (_, requests) = capturedRequests(
            fixtureSettings(model = "kimi-k3", temperature = 0.3),
            listOf(ScriptedRound("ok"))
        )
        assertNull(requests.single().temperature)
    }

    @Test
    fun `reasoning_effort 按模型能力正确处理`() = runTest {
        // 通用模型：HIGH → high；OFF → 不发送
        val (_, onRequests) = capturedRequests(
            fixtureSettings(thinkingLevel = ThinkingLevel.HIGH),
            listOf(ScriptedRound("ok"))
        )
        assertEquals("high", onRequests.single().reasoningEffort)

        val (_, offRequests) = capturedRequests(
            fixtureSettings(thinkingLevel = ThinkingLevel.OFF),
            listOf(ScriptedRound("ok"))
        )
        assertNull(offRequests.single().reasoningEffort)

        // kimi-k3：medium 就近映射为 high
        val (_, kimiRequests) = capturedRequests(
            fixtureSettings(model = "kimi-k3", thinkingLevel = ThinkingLevel.MEDIUM),
            listOf(ScriptedRound("ok"))
        )
        assertEquals("high", kimiRequests.single().reasoningEffort)

        // DeepSeek Flash 族：OFF(none) 显式关闭思考；通用模型 none → 不发送
        val (_, dsRequests) = capturedRequests(
            fixtureSettings(model = "deepseek-v4.1-flash", thinkingLevel = ThinkingLevel.OFF),
            listOf(ScriptedRound("ok"))
        )
        assertEquals("none", dsRequests.single().reasoningEffort)

        val (_, genericNone) = capturedRequests(
            fixtureSettings(model = "gpt-4o-mini", thinkingLevel = ThinkingLevel.OFF),
            listOf(ScriptedRound("ok"))
        )
        assertNull(genericNone.single().reasoningEffort)
    }

    @Test
    fun `stream 状态与实际请求模式一致`() = runTest {
        val (_, streamOn) = capturedRequests(
            fixtureSettings(stream = true),
            listOf(ScriptedRound("ok"))
        )
        assertTrue(streamOn.single().stream)
        assertNotNull(streamOn.single().streamOptions)

        val (_, streamOff) = capturedRequests(
            fixtureSettings(stream = false),
            listOf(ScriptedRound("ok"))
        )
        assertEquals(false, streamOff.single().stream)
        assertNull(streamOff.single().streamOptions)
    }

    @Test
    fun `工具开关与最终工具定义一致`() = runTest {
        val tool = FixtureTool("lookup")
        val client = ScriptedClient(listOf(ScriptedRound("ok")))
        val runner = fixtureRunner(tools = listOf(tool), client = client)
        runner.run(
            1L, "hi",
            fixtureSettings(enabled = arrayOf("lookup")),
            personaPrompt = null
        ).toList()
        val enabled = client.requests.single()
        assertTrue(enabled.tools != null && enabled.tools!!.size == 1)
        assertEquals("lookup", enabled.tools!!.single().function?.name)

        val offClient = ScriptedClient(listOf(ScriptedRound("ok")))
        fixtureRunner(tools = listOf(tool), client = offClient).run(
            1L, "hi",
            fixtureSettings(enabled = emptyArray()),
            personaPrompt = null
        ).toList()
        assertNull(offClient.requests.single().tools)
    }

    @Test
    fun `模型能力元数据缺失时保持合理兼容`() = runTest {
        // 无 /models 缓存：温度默认、effort 按策略映射、请求正常发出
        val (_, requests) = capturedRequests(
            fixtureSettings(thinkingLevel = ThinkingLevel.LOW),
            listOf(ScriptedRound("ok"))
        )
        assertEquals(0.7, requests.single().temperature!!, 0.0)
        assertEquals("low", requests.single().reasoningEffort)
    }

    @Test
    fun `max_tokens 默认不限制`() = runTest {
        val (_, requests) = capturedRequests(
            fixtureSettings(),
            listOf(ScriptedRound("ok"))
        )
        assertNull(requests.single().maxTokens)
    }

    @Test
    fun `重试请求不丢失关键参数`() = runTest {
        val client = ScriptedClient(
            listOf(
                ScriptedRound(content = "", error = IOException("connection reset")),
                ScriptedRound("recovered")
            )
        )
        val tool = FixtureTool("lookup")
        val runner = fixtureRunner(tools = listOf(tool), client = client)
        runner.run(
            1L, "hi",
            fixtureSettings(model = "gpt-4o-mini", temperature = 0.4, enabled = arrayOf("lookup")),
            personaPrompt = null
        ).toList()

        assertEquals(2, client.requests.size)
        val first = client.requests[0]
        val second = client.requests[1]
        assertEquals(first.model, second.model)
        assertEquals(first.temperature, second.temperature)
        assertEquals(first.tools?.map { it.function?.name }, second.tools?.map { it.function?.name })

        // 快照链：built(0) → failed(network) → built(1) → completed
        val chain = RequestTracer.recentTraces()
        assertEquals(listOf("built", "failed", "built", "completed"), chain.map { it.stage })
        assertEquals(1, chain.last { it.stage == "built" }.attempt)
        assertEquals("stop", chain.last { it.stage == "completed" }.finishReason)
    }

    @Test
    fun `流式与非流式请求参数处理一致`() = runTest {
        val streamClient = ScriptedClient(listOf(ScriptedRound("ok")))
        val nonStreamClient = ScriptedClient(listOf(ScriptedRound("ok")))
        fixtureRunner(client = streamClient).run(
            1L, "hi", fixtureSettings(stream = true, temperature = 0.5, thinkingLevel = ThinkingLevel.HIGH), null
        ).toList()
        fixtureRunner(client = nonStreamClient).run(
            1L, "hi", fixtureSettings(stream = false, temperature = 0.5, thinkingLevel = ThinkingLevel.HIGH), null
        ).toList()

        val a = streamClient.requests.single()
        val b = nonStreamClient.requests.single()
        // 除 stream 相关字段外其余关键参数完全一致
        assertEquals(a.model, b.model)
        assertEquals(a.temperature, b.temperature)
        assertEquals(a.reasoningEffort, b.reasoningEffort)
        assertEquals(a.maxTokens, b.maxTokens)
        assertEquals(a.tools?.map { it.function?.name }, b.tools?.map { it.function?.name })
        assertEquals(a.messages.size, b.messages.size)
    }

    @Test
    fun `请求失败场景记录错误类型`() = runTest {
        val client = ScriptedClient(
            listOf(ScriptedRound(content = "", error = IOException("simulated network failure")))
        )
        val runner = fixtureRunner(client = client)
        runner.run(1L, "hello", fixtureSettings(), personaPrompt = null).toList()

        val failed = RequestTracer.recentTraces().lastOrNull { it.stage == "failed" }
        assertNotNull(failed)
        assertEquals("network", failed!!.errorType)
        assertEquals("simulated network failure", failed.errorDetail)
    }
}
