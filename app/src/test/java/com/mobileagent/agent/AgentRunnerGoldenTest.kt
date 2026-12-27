package com.mobileagent.agent

import com.mobileagent.net.WireFunctionCall
import com.mobileagent.net.WireToolCall
import com.mobileagent.net.WireUsage
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WP-2.1 步骤 0：AgentRunner 特征化 golden 回放（基础三场景）。
 *
 * 这些用例**不做细粒度断言**，只比对「整体可观测行为快照」：
 * AgentEvent 序列、请求序列摘要、落库消息摘要。
 * 目的是在拆分 `run()` 之前把现状钉住，拆分后快照不变即证明语义未改。
 *
 * 基线不是手抄的：文件不存在时测试会把当前行为写进 golden 目录下的 json 并失败，
 * 提示「基线已生成，请重跑」；文件存在时严格比对，不一致打印 diff。
 *
 * 快照渲染与比对机制在 [GoldenSupport]，与 [AgentRunnerGoldenExtraTest] 共用。
 */
internal class AgentRunnerGoldenTest {

    // ---------- 场景 1：普通回答，无工具 ----------
    @Test
    fun `golden 普通回答无工具`() = runTest {
        val client = GoldenClient(listOf(GoldenRound("你好，我是助手。", usage = WireUsage(10, 5))))
        val run = GoldenSupport.runScenario(
            client = client,
            tool = GoldenTool(),
            userText = "你好",
            settings = GoldenSupport.settings()
        )

        GoldenSupport.assertGolden("plain-answer", GoldenSupport.snapshot(run))
    }

    // ---------- 场景 2：工具调用成功 ----------
    @Test
    fun `golden 工具调用成功`() = runTest {
        val tool = GoldenTool()
        val client = GoldenClient(
            listOf(
                GoldenRound("", listOf(toolCall("c1", "echo", "{\"q\":\"hi\"}")), WireUsage(20, 8)),
                GoldenRound("查询结果是 ok:hi", usage = WireUsage(30, 6))
            )
        )
        val run = GoldenSupport.runScenario(
            client = client,
            tool = tool,
            userText = "帮我查 hi",
            settings = GoldenSupport.settings("echo")
        )

        assertEquals("工具应被调用一次", 1, tool.invocations)
        GoldenSupport.assertGolden("tool-success", GoldenSupport.snapshot(run))
    }

    // ---------- 场景 3：工具调用失败 ----------
    @Test
    fun `golden 工具调用失败`() = runTest {
        val tool = GoldenTool(shouldFail = true)
        val client = GoldenClient(
            listOf(
                GoldenRound("", listOf(toolCall("c1", "echo", "{\"q\":\"x\"}")), WireUsage(20, 8)),
                GoldenRound("工具失败了，我换个说法", usage = WireUsage(30, 6))
            )
        )
        val run = GoldenSupport.runScenario(
            client = client,
            tool = tool,
            userText = "查 x",
            settings = GoldenSupport.settings("echo")
        )

        val toolEnd = run.events.filterIsInstance<AgentEvent.ToolEnd>().single()
        assertTrue("工具应报告失败", !toolEnd.ok)
        GoldenSupport.assertGolden("tool-failure", GoldenSupport.snapshot(run))
    }

    private fun toolCall(id: String, name: String, args: String) =
        WireToolCall(id = id, function = WireFunctionCall(name = name, arguments = args))
}
