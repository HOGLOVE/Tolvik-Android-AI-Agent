package com.mobileagent.agent

import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 收尾与止损阶段（1.23.50 从 `AgentRunner.run` 抽出）的行为：
 * 三处软收尾注入各自只生效一次、三条上限的宽限轮与硬停、防空转强停与提醒的去重。
 *
 * 抽出前的等价逻辑散在 `run()` 的循环三处，靠 golden 回放间接覆盖；
 * 抽成纯对象后可以逐分支直接断言，不必起 DAO 与网络。
 */
class WrapUpStageTest {

    private fun stage(
        wrapUpAfterMs: Long? = null,
        wrapUpSignal: (() -> Boolean)? = null,
        runLimits: RunLimits? = null,
        now: () -> Long = { 0L },
        runStartedAt: Long = 0L,
        stallNudgeRounds: Int = 3
    ) = WrapUpStage(
        wrapUpAfterMs = wrapUpAfterMs,
        wrapUpSignal = wrapUpSignal,
        runLimits = runLimits,
        clock = now,
        runStartedAt = runStartedAt,
        stallNudgeRounds = stallNudgeRounds
    )

    private fun HistoryItem.text(): String? = wire.content?.jsonPrimitive?.contentOrNull

    // ---- 软收尾注入 ----

    @Test
    fun `no budgets injects nothing`() {
        val s = stage()
        assertTrue(s.softWrapUps(round = 1, runOutputTokens = 0).isEmpty())
        assertTrue(s.softWrapUps(round = 9, runOutputTokens = 0).isEmpty())
    }

    @Test
    fun `time budget does not inject on first round`() {
        // 首轮就收尾等于白跑一趟，判定见 shouldWrapUp
        val s = stage(wrapUpAfterMs = 1_000L, now = { 5_000L })
        assertTrue(s.softWrapUps(round = 1, runOutputTokens = 0).isEmpty())
    }

    @Test
    fun `time budget injects once after it is spent`() {
        val s = stage(wrapUpAfterMs = 1_000L, now = { 5_000L })
        val first = s.softWrapUps(round = 2, runOutputTokens = 0)
        assertEquals(1, first.size)
        assertEquals(WrapUpTexts.ASK_FOR_CONCLUSION, first.single().text())
        // 预算会反复判真，但标记已置位 → 不再注入
        assertTrue(s.softWrapUps(round = 3, runOutputTokens = 0).isEmpty())
    }

    @Test
    fun `token signal does not inject on first round`() {
        val s = stage(wrapUpSignal = { true })
        assertTrue(s.softWrapUps(round = 1, runOutputTokens = 0).isEmpty())
    }

    @Test
    fun `token signal injects once from second round`() {
        val s = stage(wrapUpSignal = { true })
        val first = s.softWrapUps(round = 2, runOutputTokens = 0)
        assertEquals(1, first.size)
        assertEquals(WrapUpTexts.BUDGET_SIGNAL, first.single().text())
        assertTrue(s.softWrapUps(round = 3, runOutputTokens = 0).isEmpty())
    }

    @Test
    fun `output budget injects once and flips the public flag`() {
        val s = stage(runLimits = RunLimits(outputTokenBudget = 100))
        assertFalse(s.outputWrapUpInjected)
        // 未到顶：不注入
        assertTrue(s.softWrapUps(round = 2, runOutputTokens = 99).isEmpty())
        assertFalse(s.outputWrapUpInjected)
        val hit = s.softWrapUps(round = 3, runOutputTokens = 100)
        assertEquals(1, hit.size)
        assertEquals(WrapUpTexts.BUDGET_SIGNAL, hit.single().text())
        assertTrue(s.outputWrapUpInjected)
        assertTrue(s.softWrapUps(round = 4, runOutputTokens = 500).isEmpty())
    }

    @Test
    fun `all three soft wrap ups can fire in the same round`() {
        // 顺序固定：token 预算 → 时间预算 → 输出预算
        val s = stage(
            wrapUpAfterMs = 1_000L,
            wrapUpSignal = { true },
            runLimits = RunLimits(outputTokenBudget = 10),
            now = { 2_000L }
        )
        val notices = s.softWrapUps(round = 2, runOutputTokens = 10)
        assertEquals(3, notices.size)
        assertEquals(WrapUpTexts.BUDGET_SIGNAL, notices[0].text())
        assertEquals(WrapUpTexts.ASK_FOR_CONCLUSION, notices[1].text())
        assertEquals(WrapUpTexts.BUDGET_SIGNAL, notices[2].text())
    }

    // ---- 三条上限到顶 ----

    @Test
    fun `no limit reached means keep going`() {
        val s = stage()
        val stop = s.budgetStop(
            round = 1,
            maxToolRounds = 0,
            toolCallCounter = 0,
            pendingToolCalls = 1,
            runOutputTokens = 0,
            hasTaskState = false
        )
        assertEquals(WrapUpStage.BudgetStop.None, stop)
    }

    @Test
    fun `round limit gives one grace round then stops`() {
        val s = stage()
        // 有任务状态层：先给收尾机会
        val grace = s.budgetStop(
            round = 5,
            maxToolRounds = 5,
            toolCallCounter = 0,
            pendingToolCalls = 1,
            runOutputTokens = 0,
            hasTaskState = true
        )
        assertTrue(grace is WrapUpStage.BudgetStop.AwaitConclusion)
        assertEquals(WrapUpTexts.ASK_FOR_CONCLUSION, (grace as WrapUpStage.BudgetStop.AwaitConclusion).notice.text())
        assertTrue(s.forceStopArmed)
        // 宽限轮后仍在调工具 → 硬停
        val stopped = s.budgetStop(
            round = 6,
            maxToolRounds = 5,
            toolCallCounter = 0,
            pendingToolCalls = 1,
            runOutputTokens = 0,
            hasTaskState = true
        )
        assertEquals(
            WrapUpStage.BudgetStop.Reason.ROUND,
            (stopped as WrapUpStage.BudgetStop.Exhausted).reason
        )
    }

    @Test
    fun `round limit without task state stops immediately`() {
        // 没有任务状态层就无处可恢复，宽限轮没有意义
        val s = stage()
        val stopped = s.budgetStop(
            round = 5,
            maxToolRounds = 5,
            toolCallCounter = 0,
            pendingToolCalls = 1,
            runOutputTokens = 0,
            hasTaskState = false
        )
        assertEquals(
            WrapUpStage.BudgetStop.Reason.ROUND,
            (stopped as WrapUpStage.BudgetStop.Exhausted).reason
        )
        assertFalse(s.forceStopArmed)
    }

    @Test
    fun `tool call budget gives grace round even without task state`() {
        // 子代理无任务状态层，但工具调用预算同样给一次收尾机会
        val s = stage(runLimits = RunLimits(maxToolCalls = 5))
        val grace = s.budgetStop(
            round = 1,
            maxToolRounds = 0,
            toolCallCounter = 4,
            pendingToolCalls = 2,
            runOutputTokens = 0,
            hasTaskState = false
        )
        assertTrue(grace is WrapUpStage.BudgetStop.AwaitConclusion)
        val stopped = s.budgetStop(
            round = 2,
            maxToolRounds = 0,
            toolCallCounter = 4,
            pendingToolCalls = 2,
            runOutputTokens = 0,
            hasTaskState = false
        )
        assertEquals(
            WrapUpStage.BudgetStop.Reason.TOOL_CALL,
            (stopped as WrapUpStage.BudgetStop.Exhausted).reason
        )
    }

    @Test
    fun `tool call budget not exceeded when counter plus pending fits`() {
        val s = stage(runLimits = RunLimits(maxToolCalls = 5))
        // 4 + 1 = 5 恰好用完，不算突破
        assertEquals(
            WrapUpStage.BudgetStop.None,
            s.budgetStop(
                round = 1,
                maxToolRounds = 0,
                toolCallCounter = 4,
                pendingToolCalls = 1,
                runOutputTokens = 0,
                hasTaskState = true
            )
        )
    }

    @Test
    fun `output budget stop skips the grace round`() {
        // 输出预算的收尾指令已在软收尾阶段注入过，这里不再重复给宽限轮
        val s = stage(runLimits = RunLimits(outputTokenBudget = 100))
        s.softWrapUps(round = 2, runOutputTokens = 100)
        assertTrue(s.outputWrapUpInjected)
        val stopped = s.budgetStop(
            round = 3,
            maxToolRounds = 0,
            toolCallCounter = 0,
            pendingToolCalls = 1,
            runOutputTokens = 100,
            hasTaskState = true
        )
        assertEquals(
            WrapUpStage.BudgetStop.Reason.OUTPUT,
            (stopped as WrapUpStage.BudgetStop.Exhausted).reason
        )
        assertFalse(s.forceStopArmed)
    }

    @Test
    fun `grace round shares the armed flag with loop guard`() {
        // 两条路径共用同一枚标记：轮次到顶给过宽限轮后，防空转宽限轮不再给
        val s = stage()
        s.budgetStop(
            round = 5,
            maxToolRounds = 5,
            toolCallCounter = 0,
            pendingToolCalls = 1,
            runOutputTokens = 0,
            hasTaskState = true
        )
        assertTrue(s.forceStopArmed)
        assertEquals(
            WrapUpStage.LoopGuard.HardStop,
            s.loopGuard(pendingToolCalls = 1, stall = 0, signal = null)
        )
    }

    // ---- 防空转 ----

    @Test
    fun `no loop signal and no stall does nothing`() {
        val s = stage()
        assertEquals(
            WrapUpStage.LoopGuard.None,
            s.loopGuard(pendingToolCalls = 1, stall = 0, signal = null)
        )
    }

    @Test
    fun `force stop signal gives a grace round first`() {
        val s = stage()
        val grace = s.loopGuard(
            pendingToolCalls = 1,
            stall = 0,
            signal = LoopDetector.Signal.FORCE_STOP
        )
        assertTrue(grace is WrapUpStage.LoopGuard.GraceRound)
        assertEquals(WrapUpTexts.FORCE_STOP, (grace as WrapUpStage.LoopGuard.GraceRound).notice.text())
        assertTrue(s.forceStopArmed)
    }

    @Test
    fun `armed force stop hard stops only when tools keep being called`() {
        val s = stage()
        s.loopGuard(pendingToolCalls = 1, stall = 0, signal = LoopDetector.Signal.FORCE_STOP)
        // 宽限轮后模型改成纯文本回答（不再调工具）→ 不硬停
        assertEquals(
            WrapUpStage.LoopGuard.None,
            s.loopGuard(pendingToolCalls = 0, stall = 0, signal = null)
        )
        // 仍在调工具 → 硬停
        assertEquals(
            WrapUpStage.LoopGuard.HardStop,
            s.loopGuard(pendingToolCalls = 2, stall = 0, signal = null)
        )
    }

    @Test
    fun `nudge fires once per run`() {
        val s = stage()
        val nudge = s.loopGuard(
            pendingToolCalls = 1,
            stall = 0,
            signal = LoopDetector.Signal.NUDGE
        )
        assertTrue(nudge is WrapUpStage.LoopGuard.Nudge)
        assertEquals(WrapUpTexts.NO_PROGRESS_NUDGE, (nudge as WrapUpStage.LoopGuard.Nudge).notice.text())
        // 同一 run 不重复提醒
        assertEquals(
            WrapUpStage.LoopGuard.None,
            s.loopGuard(pendingToolCalls = 1, stall = 0, signal = LoopDetector.Signal.NUDGE)
        )
    }

    @Test
    fun `stall threshold alone triggers the nudge`() {
        val s = stage(stallNudgeRounds = 3)
        assertEquals(
            WrapUpStage.LoopGuard.None,
            s.loopGuard(pendingToolCalls = 1, stall = 2, signal = null)
        )
        assertTrue(
            s.loopGuard(pendingToolCalls = 1, stall = 3, signal = null) is WrapUpStage.LoopGuard.Nudge
        )
    }

    @Test
    fun `switching tool or args in grace round disarms loop force stop`() {
        val s = stage()
        val loopKey = LoopDetector.argsKeyFor("run_shell", """{"cmd":"poll"}""")
        val otherKey = LoopDetector.argsKeyFor("read_file", """{"path":"out.mp4"}""")

        val grace = s.loopGuard(
            pendingToolCalls = 1,
            stall = 0,
            signal = LoopDetector.Signal.FORCE_STOP,
            roundCallKeys = setOf(loopKey),
            triggerKey = loopKey
        )
        assertTrue(grace is WrapUpStage.LoopGuard.GraceRound)
        assertTrue(s.forceStopArmed)

        // 下一轮换了不同工具/参数跳出原循环 → 解除强停锁并放行
        val resumed = s.loopGuard(
            pendingToolCalls = 1,
            stall = 0,
            signal = null,
            roundCallKeys = setOf(otherKey),
            triggerKey = otherKey
        )
        assertEquals(WrapUpStage.LoopGuard.None, resumed)
        assertFalse(s.forceStopArmed)
    }

    @Test
    fun `repeating same loop key in grace round triggers hard stop`() {
        val s = stage()
        val loopKey = LoopDetector.argsKeyFor("run_shell", """{"cmd":"poll"}""")
        s.loopGuard(
            pendingToolCalls = 1,
            stall = 0,
            signal = LoopDetector.Signal.FORCE_STOP,
            roundCallKeys = setOf(loopKey),
            triggerKey = loopKey
        )
        assertEquals(
            WrapUpStage.LoopGuard.HardStop,
            s.loopGuard(
                pendingToolCalls = 1,
                stall = 0,
                signal = LoopDetector.Signal.FORCE_STOP,
                roundCallKeys = setOf(loopKey),
                triggerKey = loopKey
            )
        )
    }

    @Test
    fun `returning to same loop key after disarming hard stops immediately`() {
        val s = stage()
        val loopKey = LoopDetector.argsKeyFor("run_shell", """{"cmd":"poll"}""")
        val otherKey = LoopDetector.argsKeyFor("read_file", """{"path":"out.mp4"}""")

        // 首次命中 → 给一次宽限轮
        assertTrue(
            s.loopGuard(1, 0, LoopDetector.Signal.FORCE_STOP, setOf(loopKey), loopKey)
                is WrapUpStage.LoopGuard.GraceRound
        )
        // 换工具跳出 → 解锁放行
        assertEquals(
            WrapUpStage.LoopGuard.None,
            s.loopGuard(1, 0, null, setOf(otherKey), otherKey)
        )
        assertFalse(s.forceStopArmed)

        // 再次回到同一 loopKey 触发 FORCE_STOP → 不再给第二次宽限轮，直接硬停
        assertEquals(
            WrapUpStage.LoopGuard.HardStop,
            s.loopGuard(1, 0, LoopDetector.Signal.FORCE_STOP, setOf(loopKey), loopKey)
        )
    }
}
