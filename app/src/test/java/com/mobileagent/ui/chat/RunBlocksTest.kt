package com.mobileagent.ui.chat

import com.mobileagent.model.Attachment
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.STATUS_OK
import com.mobileagent.model.ToolCallEntity
import com.mobileagent.ui.chat.components.AssistantRound
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RunBlocksTest {

    private fun msg(
        id: Long,
        toolCalls: String? = null,
        content: String = "",
        reasoning: String? = null,
        reasoningMs: Long? = null
    ) = MessageEntity(
        id = id,
        sessionId = 1,
        role = ROLE_ASSISTANT,
        content = content,
        toolCallsJson = toolCalls,
        toolCallId = null,
        name = null,
        model = null,
        status = STATUS_OK,
        createdAt = id,
        reasoningContent = reasoning,
        reasoningMs = reasoningMs
    )

    private fun toolCalls(vararg names: String): String =
        names.joinToString(prefix = "[", postfix = "]") { name ->
            """{"id":"call_$name","function":{"name":"$name","arguments":"{}"}}"""
        }

    private fun call(
        id: Long,
        ok: Boolean = true,
        elapsed: Long = 10L,
        name: String = "run_shell"
    ) = ToolCallEntity(
        id = id,
        messageId = id,
        name = name,
        argsJson = "{}",
        resultText = "ok",
        ok = ok,
        elapsedMs = elapsed,
        createdAt = id
    )

    private fun round(
        id: Long,
        calls: List<ToolCallEntity> = emptyList(),
        content: String = "",
        reasoning: String? = null,
        reasoningMs: Long? = null
    ): AssistantRound = AssistantRound(
        message = msg(
            id = id,
            toolCalls = if (calls.isEmpty()) null else toolCalls("run_shell"),
            content = content,
            reasoning = reasoning,
            reasoningMs = reasoningMs
        ),
        calls = calls,
        images = listOf<List<Attachment>>()
    )

    @Test
    fun `空输入返回空布局`() {
        val layout = RunBlocks.split(emptyList())
        assertTrue(layout.blocks.isEmpty())
        assertNull(layout.finalRound)
        assertTrue(layout.isPlain)
    }

    @Test
    fun `单条最终回答不折叠`() {
        val layout = RunBlocks.split(listOf(round(1, content = "答完了")))
        assertTrue(layout.blocks.isEmpty())
        assertTrue(layout.isPlain)
        assertEquals(1L, layout.finalRound?.message?.id)
    }

    @Test
    fun `纯工具轮收成一块`() {
        val layout = RunBlocks.split(
            listOf(
                round(1, calls = listOf(call(1))),
                round(2, calls = listOf(call(2))),
                round(3, content = "最终回答")
            )
        )
        assertEquals(1, layout.blocks.size)
        assertEquals(2, layout.blocks[0].rounds.size)
        assertEquals(2, layout.blocks[0].callCount)
        assertEquals(3L, layout.finalRound?.message?.id)
        assertFalse(layout.isPlain)
    }

    @Test
    fun `带叙述的轮开启新阶段`() {
        val layout = RunBlocks.split(
            listOf(
                round(1, calls = listOf(call(1))),
                round(2, calls = listOf(call(2)), content = "先看看目录结构"),
                round(3, calls = listOf(call(3))),
                round(4, content = "最终回答")
            )
        )
        // 第 1 轮没说话 → 自成一个无叙述阶段；第 2 轮开口 → 新阶段，第 3 轮（没说话）并进去
        assertEquals(2, layout.blocks.size)
        assertEquals(listOf(1L), layout.blocks[0].rounds.map { it.message.id })
        assertFalse(layout.blocks[0].surfaceNarration)
        assertNull(layout.blocks[0].leadNarration)
        assertEquals(listOf(2L, 3L), layout.blocks[1].rounds.map { it.message.id })
        assertTrue(layout.blocks[1].surfaceNarration)
        assertEquals("先看看目录结构", layout.blocks[1].leadNarration)
        assertFalse(layout.blocks[1].hasInnerNarration)
        assertEquals(4L, layout.finalRound?.message?.id)
    }

    @Test
    fun `每个带叙述的轮各成一个阶段`() {
        val layout = RunBlocks.split(
            listOf(
                round(1, calls = listOf(call(1)), content = "先读配置"),
                round(2, calls = listOf(call(2)), content = "再改代码"),
                round(3, content = "最终回答")
            )
        )
        assertEquals(2, layout.blocks.size)
        assertEquals("先读配置", layout.blocks[0].leadNarration)
        assertEquals("再改代码", layout.blocks[1].leadNarration)
    }

    @Test
    fun `阶段过多时最早的阶段合成一块且叙述留在明细里`() {
        val rounds = (1L..8L).map { id ->
            round(id, calls = listOf(call(id)), content = "第${id}步说明")
        } + round(9, content = "最终回答")
        val layout = RunBlocks.split(rounds)

        assertEquals(RunBlocks.MAX_VISIBLE_STAGES, layout.blocks.size)
        val merged = layout.blocks.first()
        // 8 个阶段、上限 6：最早的 3 个并成一块
        assertEquals(listOf(1L, 2L, 3L), merged.rounds.map { it.message.id })
        assertFalse(merged.surfaceNarration)
        assertNull(merged.leadNarration)
        assertTrue(merged.hasInnerNarration)
        // 其余阶段各自带叙述上浮
        layout.blocks.drop(1).forEach { assertTrue(it.surfaceNarration) }
        assertEquals(listOf(0, 1, 2, 3, 4, 5), layout.blocks.map { it.index })
    }

    @Test
    fun `块截图列表按调用序号补齐并展平`() {
        val twoCalls = AssistantRound(
            message = msg(1, toolCalls = toolCalls("run_shell", "run_shell")),
            calls = listOf(call(1), call(2)),
            images = listOf(listOf(Attachment("a.png", "a.png", "image/png", Attachment.KIND_IMAGE)))
        )
        val oneCall = round(2, calls = listOf(call(3)))
        val block = ToolBlock(listOf(twoCalls, oneCall), 0)

        assertEquals(3, block.calls.size)
        assertEquals(3, block.images.size)
        assertEquals(1, block.images[0].size)
        assertTrue(block.images[1].isEmpty())
        assertTrue(block.images[2].isEmpty())
    }

    @Test
    fun `思考过程也压进同一块`() {
        val layout = RunBlocks.split(
            listOf(
                round(1, calls = listOf(call(1))),
                round(2, calls = listOf(call(2)), reasoning = "得先确认端口"),
                round(3, content = "最终回答")
            )
        )
        assertEquals(1, layout.blocks.size)
        assertEquals(listOf(1L, 2L), layout.blocks[0].rounds.map { it.message.id })
        assertTrue(layout.blocks[0].hasNarration)
    }

    @Test
    fun `占位符不算叙述`() {
        val layout = RunBlocks.split(
            listOf(
                round(1, calls = listOf(call(1)), content = RUN_PLACEHOLDER_CONTENT),
                round(2, calls = listOf(call(2)), content = RUN_PLACEHOLDER_CONTENT),
                round(3, content = "最终回答")
            )
        )
        // 两轮都是占位符 → 都算纯执行，合成同一块
        assertEquals(1, layout.blocks.size)
        assertFalse(layout.blocks[0].hasNarration)
    }

    @Test
    fun `块统计失败次数与总耗时`() {
        val layout = RunBlocks.split(
            listOf(
                round(1, calls = listOf(call(1, ok = false, elapsed = 30L), call(2, elapsed = 20L))),
                round(2, content = "最终回答")
            )
        )
        val block = layout.blocks.single()
        assertEquals(1, block.failedCount)
        assertEquals(50L, block.elapsedMs)
    }

    @Test
    fun `没有最终回答时中间轮仍按块折叠`() {
        val layout = RunBlocks.split(
            listOf(
                round(1, calls = listOf(call(1))),
                round(2, calls = listOf(call(2)))
            )
        )
        assertEquals(1, layout.blocks.size)
        assertNull(layout.finalRound)
    }

    @Test
    fun `写类工具计数只数会改工作区的调用`() {
        val block = RunBlocks.split(
            listOf(
                round(
                    1,
                    calls = listOf(
                        call(1, name = "read_file"),
                        call(2, name = "write_file"),
                        call(3, name = "edit_file"),
                        call(4, name = "run_shell"),
                        call(5, name = "delete_file")
                    )
                ),
                round(2, content = "最终回答")
            )
        ).blocks.single()
        assertEquals(5, block.callCount)
        assertEquals(3, block.writeCount)
    }

    @Test
    fun `同名工具失败后成功计一次自愈`() {
        val block = RunBlocks.split(
            listOf(
                round(
                    1,
                    calls = listOf(
                        call(1, name = "run_shell", ok = false),
                        call(2, name = "run_shell", ok = true),
                        call(3, name = "read_file", ok = false),
                        call(4, name = "read_file", ok = true)
                    )
                ),
                round(2, content = "最终回答")
            )
        ).blocks.single()
        assertEquals(2, block.retriedOkCount)
        assertEquals(2, block.failedCount)
        assertFalse(block.allOk)
    }

    @Test
    fun `不同名工具失败后成功不算自愈`() {
        val block = RunBlocks.split(
            listOf(
                round(
                    1,
                    calls = listOf(
                        call(1, name = "run_shell", ok = false),
                        call(2, name = "read_file", ok = true)
                    )
                ),
                round(2, content = "最终回答")
            )
        ).blocks.single()
        assertEquals(0, block.retriedOkCount)
    }

    @Test
    fun `连续成功不算自愈`() {
        val block = RunBlocks.split(
            listOf(
                round(1, calls = listOf(call(1), call(2), call(3))),
                round(2, content = "最终回答")
            )
        ).blocks.single()
        assertEquals(0, block.retriedOkCount)
        assertTrue(block.allOk)
    }

    @Test
    fun `汇总行按最后一步到耗时的顺序拼装`() {
        val block = RunBlocks.split(
            listOf(
                round(
                    1,
                    calls = listOf(
                        call(1, name = "write_file", elapsed = 700L),
                        call(2, name = "run_shell", elapsed = 800L)
                    )
                ),
                round(2, content = "最终回答")
            )
        ).blocks.single()
        val line = RunSummary.line(block, "执行命令: sh build.sh", labels())
        assertEquals("最后一步：执行命令: sh build.sh · 写 1 个文件 · 全部成功 · 耗时 1.5s", line)
    }

    @Test
    fun `汇总行跳过不足一秒的耗时`() {
        val block = RunBlocks.split(
            listOf(
                round(1, calls = listOf(call(1, elapsed = 200L))),
                round(2, content = "最终回答")
            )
        ).blocks.single()
        assertEquals("全部成功", RunSummary.line(block, null, labels()))
    }

    @Test
    fun `汇总行在无调用时为空`() {
        // 带 tool_calls 但实参为空（异常中断）：仍算中间轮，汇总行不给任何片段
        val layout = RunBlocks.split(
            listOf(
                AssistantRound(msg(1, toolCalls = toolCalls("run_shell")), emptyList(), emptyList()),
                round(2, content = "最终回答")
            )
        )
        val block = layout.blocks.single()
        assertEquals(0, block.callCount)
        assertEquals("", RunSummary.line(block, null, labels()))
    }

    private fun labels() = RunSummaryLabels(
        lastStep = "最后一步：%s",
        written = "写 %d 个文件",
        allOk = "全部成功",
        retried = "其中 %d 次重试后成功",
        elapsed = "耗时 %s"
    )

    @Test
    fun `时长格式化秒与分`() {
        assertEquals("200ms", StepTime.human(200L))
        assertEquals("1.5s", StepTime.human(1500L))
        assertEquals("12.0s", StepTime.human(12_000L))
        assertEquals("2m", StepTime.human(120_000L))
        assertEquals("2m5s", StepTime.human(125_000L))
    }

    // ---- 折叠块状态：单调前进 + 展开只受用户控制 ----

    private fun foldLabels() = RunFoldLabels(
        runningTitle = "执行中 · %d/%d",
        runningStats = "已 %d 轮 · 工具 %d 次",
        runningNow = "正在执行：%s",
        doneTitle = "执行过程 · %d 轮 · 工具 %d 次",
        allOk = "全部成功",
        failed = "%d 次失败",
        thinkingTotal = "思考共 %s"
    )

    private fun blockOf(vararg calls: ToolCallEntity) = RunBlocks.split(
        listOf(
            round(1, calls = calls.toList()),
            round(2, content = "最终回答")
        )
    ).blocks.single()

    /** 多轮块：思考量与失败项都跨轮，须按真实轮次组装，不能用 [blockOf]。 */
    private fun blockOfRounds(vararg rounds: AssistantRound) = RunBlocks.split(
        rounds.toList() + round(99, content = "最终回答")
    ).blocks.single()

    @Test
    fun `块状态只前进不回退`() {
        // 运行中且未定格 → 运行态
        assertEquals(RunFoldPhase.RUNNING, RunFold.phase(rawRunning = true, settled = false))
        // 一旦定格，即使运行标记又变真也不再回到运行态（禁止往返切换）
        assertEquals(RunFoldPhase.DONE, RunFold.phase(rawRunning = true, settled = true))
        assertEquals(RunFoldPhase.DONE, RunFold.phase(rawRunning = false, settled = false))
        assertEquals(RunFoldPhase.DONE, RunFold.phase(rawRunning = false, settled = true))
    }

    @Test
    fun `明细是否渲染只看用户是否点开`() {
        assertFalse(RunFold.showDetail(expanded = false))
        assertTrue(RunFold.showDetail(expanded = true))
    }

    @Test
    fun `运行中的一轮属于块时尾部指示行退场`() {
        // 块内已有「正在执行：xxx」副行 → 不再重复一行
        assertFalse(
            RunFold.showRunningIndicator(
                assistantRunning = true,
                lastAssistantIsIntermediate = true
            )
        )
        // 首轮中间消息未落库 / 最终回答流式输出 → 由它兜底
        assertTrue(
            RunFold.showRunningIndicator(
                assistantRunning = true,
                lastAssistantIsIntermediate = false
            )
        )
        assertTrue(
            RunFold.showRunningIndicator(
                assistantRunning = true,
                lastAssistantIsIntermediate = null
            )
        )
        // 没在跑就不出现
        assertFalse(
            RunFold.showRunningIndicator(
                assistantRunning = false,
                lastAssistantIsIntermediate = null
            )
        )
    }

    @Test
    fun `运行态标题是轮次进度加正在执行什么`() {
        val block = blockOf(call(1), call(2))
        assertEquals(
            "执行中 · 3/12 · 正在执行：run_shell",
            RunFold.title(
                block,
                RunFoldPhase.RUNNING,
                currentRound = 3,
                maxRounds = 12,
                runningTool = "run_shell",
                labels = foldLabels()
            )
        )
    }

    @Test
    fun `运行态标题没有轮次上限时不显示进度`() {
        val block = blockOf(call(1))
        assertEquals(
            "正在执行：run_shell",
            RunFold.title(
                block,
                RunFoldPhase.RUNNING,
                currentRound = 0,
                maxRounds = 0,
                runningTool = "run_shell",
                labels = foldLabels()
            )
        )
    }

    @Test
    fun `运行态副行累计统计且失败时改为失败计数`() {
        val ok = blockOf(call(1), call(2))
        assertEquals(
            "已 1 轮 · 工具 2 次 · 全部成功",
            RunFold.subtitle(ok, RunFoldPhase.RUNNING, foldLabels())
        )
        val bad = blockOf(call(1), call(2, ok = false))
        assertEquals(
            "已 1 轮 · 工具 2 次 · 1 次失败",
            RunFold.subtitle(bad, RunFoldPhase.RUNNING, foldLabels())
        )
    }

    @Test
    fun `完成态标题定格且副行消失`() {
        val block = blockOf(call(1), call(2))
        assertEquals(
            "执行过程 · 1 轮 · 工具 2 次 · 全部成功",
            RunFold.title(
                block,
                RunFoldPhase.DONE,
                currentRound = 3,
                maxRounds = 12,
                runningTool = "run_shell",
                labels = foldLabels()
            )
        )
        assertNull(RunFold.subtitle(block, RunFoldPhase.DONE, foldLabels()))
    }

    @Test
    fun `空块不报全部成功`() {
        val empty = ToolBlock(listOf(round(1, content = "只有叙述")), 0)
        assertNull(RunFold.outcome(empty, foldLabels()))
    }

    // ---- 思考片段：折叠态即要看到模型思考了多少 ----

    @Test
    fun `思考总时长按多轮求和`() {
        val block = blockOfRounds(
            round(1, calls = listOf(call(1)), reasoningMs = 1200L),
            round(2, calls = listOf(call(2)), reasoningMs = 3400L),
            round(3, calls = listOf(call(3)), reasoningMs = 400L)
        )
        assertEquals(3, block.rounds.size)
        assertEquals(5000L, block.reasoningMsTotal)
    }

    @Test
    fun `思考时长缺失按零累加`() {
        // reasoningMs 是后加列，历史消息为空：空值不参与累加，也不让整块失去思考量
        val block = blockOfRounds(
            round(1, calls = listOf(call(1)), reasoningMs = null),
            round(2, calls = listOf(call(2)), reasoningMs = 2500L),
            round(3, calls = listOf(call(3)), reasoningMs = null)
        )
        assertEquals(2500L, block.reasoningMsTotal)
    }

    @Test
    fun `有思考文本即算有思考`() {
        // 文本在、时长缺（历史消息）→ 仍算有思考
        val onlyText = blockOfRounds(
            round(1, calls = listOf(call(1)), reasoning = "先确认构建脚本在哪", reasoningMs = null)
        )
        assertTrue(onlyText.hasReasoning)
        assertEquals(0L, onlyText.reasoningMsTotal)
        // 空白文本（只有换行/空格）不算文本，时长也缺 → 无思考
        val blankText = blockOfRounds(
            round(1, calls = listOf(call(1)), reasoning = "   \n  ", reasoningMs = null)
        )
        assertFalse(blankText.hasReasoning)
    }

    @Test
    fun `有思考时长即算有思考`() {
        // 长思考但文本未落库：只看时长也要判为有思考
        val byMs = blockOfRounds(
            round(1, calls = listOf(call(1)), reasoning = null, reasoningMs = 800L)
        )
        assertTrue(byMs.hasReasoning)
        // 时长为 0 且无文本 → 无思考（0 表示没量到，不该报「思考共 0ms」）
        val zero = blockOfRounds(
            round(1, calls = listOf(call(1)), reasoning = "", reasoningMs = 0L)
        )
        assertFalse(zero.hasReasoning)
        assertEquals(0L, zero.reasoningMsTotal)
    }

    @Test
    fun `首个失败调用按时间顺序取第一条`() {
        val block = blockOfRounds(
            round(
                1,
                calls = listOf(
                    call(1, name = "read_file"),
                    call(2, name = "run_shell", ok = false),
                    call(3, name = "write_file", ok = false)
                )
            )
        )
        assertEquals(2L, block.firstErrorCall?.id)
        assertEquals("run_shell", block.firstErrorCall?.name)
        // 全成功时没有失败项可指
        val okBlock = blockOfRounds(round(1, calls = listOf(call(1), call(2))))
        assertNull(okBlock.firstErrorCall)
    }

    @Test
    fun `运行态副行在有思考时追加思考片段`() {
        val withThinking = blockOfRounds(
            round(
                1,
                calls = listOf(call(1), call(2), call(3), call(4)),
                reasoning = "先跑一遍构建看报错",
                reasoningMs = 2300L
            )
        )
        assertEquals(
            "已 1 轮 · 工具 4 次 · 全部成功 · 思考共 2.3s",
            RunFold.subtitle(withThinking, RunFoldPhase.RUNNING, foldLabels())
        )
        // 无思考：副行保持原样，不出现空的「思考共」
        val withoutThinking = blockOfRounds(
            round(1, calls = listOf(call(1), call(2), call(3), call(4)))
        )
        assertEquals(
            "已 1 轮 · 工具 4 次 · 全部成功",
            RunFold.subtitle(withoutThinking, RunFoldPhase.RUNNING, foldLabels())
        )
        // 完成态副行仍为 null（语义未变，思考片段不进完成态副行）
        assertNull(RunFold.subtitle(withThinking, RunFoldPhase.DONE, foldLabels()))
    }

    @Test
    fun `历史无工具过渡轮不会在后续工具轮运行期间被拽成最终回答反复闪现`() {
        val r1 = round(1, calls = listOf(call(1)), content = "第一步")
        val r2OldText = round(2, calls = emptyList(), content = "G0.5 剧本已写完，等待确认", reasoning = "思考中", reasoningMs = 8400L)
        val r3RunningTool = round(3, calls = listOf(call(3)), content = "重新渲染分片")
        val r4StreamingPlaceholder = round(4, calls = emptyList(), content = "")

        // 状态 A：r3 正在执行工具 -> finalRound 必须为 null，r2 留在 blocks 中
        val layoutRunningTool = RunBlocks.split(listOf(r1, r2OldText, r3RunningTool), running = true)
        assertNull("工具轮执行中不应把历史无工具轮当成最终回答", layoutRunningTool.finalRound)
        assertTrue(layoutRunningTool.blocks.flatMap { it.rounds }.any { it.message.id == 2L })

        // 状态 B：进入下一步，插入空流式占位 r4 -> blocks 仍保留 r1/r2/r3，r2 不会消失或跳位
        val layoutStreamingNext = RunBlocks.split(listOf(r1, r2OldText, r3RunningTool, r4StreamingPlaceholder), running = true)
        assertEquals(4L, layoutStreamingNext.finalRound?.message?.id)
        assertEquals(
            layoutRunningTool.blocks.flatMap { it.rounds }.map { it.message.id },
            layoutStreamingNext.blocks.flatMap { it.rounds }.map { it.message.id }
        )
    }
}
