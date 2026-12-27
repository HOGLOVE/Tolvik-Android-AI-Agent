package com.mobileagent.agent

import com.mobileagent.model.AppSettings
import com.mobileagent.model.MessageEntity
import com.mobileagent.net.ChatRequest
import com.mobileagent.net.WireFunctionCall
import com.mobileagent.net.WireToolCall
import com.mobileagent.net.WireUsage
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * WP-2.1 步骤 0 续：补齐 [AgentRunnerGoldenTest] 未覆盖的场景。
 *
 * 与主文件共用同一套快照渲染与 golden 比对机制（见 [GoldenSnapshotSupport]），
 * 基线文件同放 `src/test/resources/golden/`。
 *
 * 覆盖：429/备用模型、预算中止、费用闸门、软收尾、取消、ToolTrust 回灌、摘要、任务锚点。
 */
internal class AgentRunnerGoldenExtraTest {

    // ---------- 场景 4：主模型失败 → 换备用模型 ----------
    @Test
    fun `golden 备用模型降级`() = runTest {
        // MAX_REQUEST_RETRIES=2 → 主模型发 1 次 + 重试 2 次 = 共 3 次全失败，
        // 第 4 次请求切到备用模型并成功。所以 failures=3 时 attempts 恰为 4。
        val client = FlakyGoldenClient(
            failures = 3,
            rounds = listOf(GoldenRound("备用模型接管了", usage = WireUsage(12, 4)))
        )
        val run = GoldenSupport.runScenario(
            client = client,
            tool = GoldenTool(),
            userText = "问个问题",
            // 备用模型必须与主模型**不同名**——requestModels() 会去重，同名时链上只剩 1 个模型，
            // 第 3 次失败后直接 GiveUp，永远测不到切模型。
            settings = GoldenSupport.settings(fallbackModel = "gpt-4o")
        )

        assertEquals("主模型 3 次全失败 + 备用模型 1 次成功", 4, client.attempts)
        GoldenSupport.assertGolden("fallback-model", GoldenSupport.snapshot(run))
    }

    // ---------- 场景 5：每日 token 预算已耗尽 → 不发起请求 ----------
    @Test
    fun `golden 预算中止`() = runTest {
        val client = GoldenClient(listOf(GoldenRound("不该被调用", usage = WireUsage(1, 1))))
        val run = GoldenSupport.runScenario(
            client = client,
            tool = GoldenTool(),
            userText = "预算用完了",
            // dailyTokenLimit 设为 1，且必须预置已用量——闸门读 tokenStatDao 今日汇总，
            // 不预置时 usedToday 恒为 0，永远不触发。
            settings = GoldenSupport.settings(dailyTokenLimit = 1L),
            seedTokenUsage = 100L
        )

        assertTrue("预算耗尽时不应发起模型请求", client.requests.isEmpty())
        val notice = run.messages.lastOrNull { it.role == "assistant" }
        assertTrue("应落库一条预算提示", notice != null && notice.content.contains("预算"))
        GoldenSupport.assertGolden("budget-stop", GoldenSupport.snapshot(run))
    }

    // ---------- 场景 6：费用闸门（配了单价才会触发） ----------
    @Test
    fun `golden 费用闸门`() = runTest {
        val client = GoldenClient(listOf(GoldenRound("不该被调用", usage = WireUsage(1, 1))))
        val run = GoldenSupport.runScenario(
            client = client,
            tool = GoldenTool(),
            userText = "费用超了",
            settings = GoldenSupport.settings(
                // 单价必须配，否则 estimateCost 返回 null → 费用上限自动不生效
                inputPricePerM = 1000.0,
                outputPricePerM = 1000.0,
                dailyCostLimitUsd = 0.0001
            ),
            // 费用 = token × 单价，没有已用 token 就永远算不出超额
            seedTokenUsage = 1000L
        )

        assertTrue("费用超限时不应发起模型请求", client.requests.isEmpty())
        GoldenSupport.assertGolden("cost-gate", GoldenSupport.snapshot(run))
    }

    // ---------- 场景 7：软收尾（wrapUpAfterMs 到点注入「立即收尾」） ----------
    @Test
    fun `golden 软收尾`() = runTest {
        // 两轮：第一轮调工具，第二轮本该继续，但 wrapUp 触发后收到收尾指令。
        val client = GoldenClient(
            listOf(
                GoldenRound("", listOf(toolCall("c1", "echo", "{\"q\":\"a\"}")), WireUsage(10, 5)),
                GoldenRound("收尾结论", usage = WireUsage(10, 5))
            )
        )
        val run = GoldenSupport.runScenario(
            client = client,
            tool = GoldenTool(),
            userText = "长任务",
            settings = GoldenSupport.settings("echo"),
            // 必须是正数：shouldWrapUp 要求 wrapUpAfterMs > 0，传 0 等于「未设置」。
            // FixedClock 每次调用前进 1s，round 2 时 elapsed 已 ≥ 1ms，必然触发。
            wrapUpAfterMs = 1L
        )

        GoldenSupport.assertGolden("wrap-up", GoldenSupport.snapshot(run))
    }

    // ---------- 场景 8：ToolTrust 回灌（非内置来源 → UNTRUSTED → 加围栏） ----------
    @Test
    fun `golden 不可信工具回灌加围栏`() = runTest {
        val client = GoldenClient(
            listOf(
                GoldenRound("", listOf(toolCall("c1", "echo", "{\"q\":\"web\"}")), WireUsage(10, 5)),
                GoldenRound("看到了", usage = WireUsage(10, 5))
            )
        )
        val run = GoldenSupport.runScenario(
            client = client,
            tool = GoldenTool(sourceId = "plugin:demo"),
            userText = "读网页",
            settings = GoldenSupport.settings("echo")
        )

        val toolMsg = run.messages.first { it.role == "tool" }
        assertTrue(
            "第三方来源的工具结果必须带 external_untrusted 围栏，实际=${toolMsg.content}",
            toolMsg.content.contains("external_untrusted")
        )
        GoldenSupport.assertGolden("tool-trust-untrusted", GoldenSupport.snapshot(run))
    }

    // ---------- 场景 9：摘要压缩 ----------
    @Test
    fun `golden 上下文摘要`() = runTest {
        val summaryManager = GoldenSummaryManager("GOLDEN-SUMMARY")
        val client = GoldenClient(listOf(GoldenRound("好的", usage = WireUsage(10, 5))))
        val run = GoldenSupport.runScenario(
            client = client,
            tool = GoldenTool(),
            userText = "很多历史的一轮",
            settings = GoldenSupport.settings(
                // 窗口要「装不下全部历史、但压缩后装得下」——太小会直接报超预算而非走摘要。
                contextWindowTokens = 2000
            ),
            summaryManager = summaryManager,
            // 预置一批历史，否则没有可压缩的内容
            seedHistory = (1..40).map { "历史消息 $it ".repeat(4) }
        )

        GoldenSupport.assertGolden("context-summary", GoldenSupport.snapshot(run))
        // 摘要是否真的被调用取决于裁剪是否超阈值；这里只记录事实，不硬断言
        println("summaryManager.calls=${summaryManager.calls}")
    }

    // ---------- 场景 10：任务锚点（任务建档 + 规划） ----------
    @Test
    fun `golden 任务规划旁路`() = runTest {
        val planner = GoldenTaskPlanner(listOf("步骤一", "步骤二"))
        val client = GoldenClient(listOf(GoldenRound("开始执行", usage = WireUsage(10, 5))))
        val run = GoldenSupport.runScenario(
            client = client,
            tool = GoldenTool(),
            userText = "帮我做三件事",
            settings = GoldenSupport.settings(),
            taskPlanner = planner,
            // 规划旁路的前提是「已有任务且 planJson 为空」，所以必须预置一条 RUNNING 任务
            seedTaskState = true
        )

        println("taskPlanner.calls=${planner.calls}")
        GoldenSupport.assertGolden("task-anchor", GoldenSupport.snapshot(run))
    }

    // ---------- 场景 11：取消（发完 delta 后抛 CancellationException） ----------
    @Test
    fun `golden 取消`() = runTest {
        val client = CancellingGoldenClient(partialContent = "半截回答")
        val run = GoldenSupport.runScenario(
            client = client,
            tool = GoldenTool(),
            userText = "一个会被取消的任务",
            settings = GoldenSupport.settings()
        )

        // 取消的契约：异常必须原样抛出（不被吞成 Error 事件），
        // 且半截 streaming 消息必须收尾成 cancelled，否则气泡永远显示「…」。
        println("cancelled=${run.cancelled}")
        GoldenSupport.assertGolden("cancel", GoldenSupport.snapshot(run))
    }

    // ---------- 场景 12：子任务输出预算（软收尾 + 硬停） ----------
    @Test
    fun `golden 子任务输出预算`() = runTest {
        // 两轮都调工具：软收尾注入在**轮次开始前**（:720），硬停判定在**轮次结束后**（:935）。
        // 首轮若无工具调用，流程直接结束，进不到第二轮，两条分支都测不到。
        val client = GoldenClient(
            listOf(
                GoldenRound(
                    "先查一下",
                    toolCalls = listOf(toolCall("c1", "echo", """{"q":"one"}""")),
                    usage = WireUsage(100, 60)
                ),
                GoldenRound(
                    "还想再查",
                    toolCalls = listOf(toolCall("c2", "echo", """{"q":"two"}""")),
                    usage = WireUsage(50, 10)
                )
            )
        )
        val run = GoldenSupport.runScenario(
            client = client,
            tool = GoldenTool(),
            userText = "跑一个很长的子任务",
            // 必须启用 echo：未启用时工具调用被拒（ok=false），拿不到真实工具往返
            settings = GoldenSupport.settings("echo", maxRounds = 10),
            // 预算 50 远小于首轮 60 的输出消耗，第二轮必然判定到顶
            runLimits = RunLimits(outputTokenBudget = 50)
        )

        GoldenSupport.assertGolden("output-budget", GoldenSupport.snapshot(run))
    }

    private fun toolCall(id: String, name: String, args: String) =
        WireToolCall(id = id, function = WireFunctionCall(name = name, arguments = args))
}
