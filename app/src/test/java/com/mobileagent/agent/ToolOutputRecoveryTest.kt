package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 预算耗尽后的恢复通道与熔断（1.23.38）。
 *
 * 背景（真机证据）：上下文预算耗尽后，所有工具结果都只剩一句「预算已用尽」，
 * 其中也包括提示语自己指明的续读入口 recall_history。模型按提示去读，读回来
 * 还是同一句，于是不断换工具、换 offset，直到轮次上限——用户看到的就是卡死。
 *
 * 这里验证两件事，全部按**行为**断言：
 * - 恢复通道：声明了 recoveryChars 的工具在预算为 0 时仍能交付正文，
 *   且不占主预算、不动协议池、次数用尽后正常回落；
 * - 熔断：连续多次只剩最短提示后，交付文案升级为「停止调用工具」的明确指令。
 */
class ToolOutputRecoveryTest {

    private val metadata = ToolOutputMetadata.DEFAULT

    /** 一个上下文已经被历史吃满的账本：主预算为 0，只剩协议池。 */
    private fun exhaustedLedger(
        protocolMessages: Int = 4,
        recoveryCallsPerRound: Int = 0
    ) = newToolOutputLedger(
        historyUsedChars = 100_000,
        historyBudgetChars = 100_000,
        inputChars = 0,
        protocolMessages = protocolMessages,
        recoveryCallsPerRound = recoveryCallsPerRound
    )

    private fun recoveryPolicy(chars: Int = 7_000) = ToolOutputPolicy(
        maxInlineChars = chars,
        recoveryChars = chars
    )

    /** 基线：普通工具在预算耗尽时只剩最短提示（这是 1.23.38 之前所有工具的行为）。 */
    @Test
    fun `normal tool still degrades to shortest notice when exhausted`() {
        val ledger = exhaustedLedger()
        val text = "x".repeat(6_000)
        val rendered = renderToolResultEnvelope(text, false, ToolOutputPolicy.DEFAULT, metadata, "msg#1", 0, ledger)
        assertTrue("应落到最短提示，实际 ${rendered.text.length}", rendered.text.length <= MIN_DELIVERY_CHARS)
        assertEquals(ToolOutputStrategy.SUMMARY, rendered.strategy)
        assertEquals(1, ledger.exhaustionStreak())
    }

    /** 恢复通道：同一份耗尽预算，声明 recoveryChars 的工具仍能拿到完整正文。 */
    @Test
    fun `recovery tool delivers full text even when budget is exhausted`() {
        val ledger = exhaustedLedger(recoveryCallsPerRound = RECOVERY_CALLS_PER_ROUND)
        val text = "x".repeat(6_000)
        val rendered = renderToolResultEnvelope(text, false, recoveryPolicy(), metadata, "msg#2", 0, ledger)
        assertEquals(ToolOutputStrategy.FULL, rendered.strategy)
        assertEquals(text.length, rendered.text.length)
        assertEquals("恢复交付不得累计熔断计数", 0, ledger.exhaustionStreak())
    }

    /** 恢复交付不占主预算、不动协议池：否则会把「保底提示额度」也吃光。 */
    @Test
    fun `recovery delivery does not consume main budget or protocol pool`() {
        val ledger = exhaustedLedger(protocolMessages = 2, recoveryCallsPerRound = 1)
        val protocolBefore = ledger.protocolRemaining()
        val budgetBefore = ledger.snapshot().remainingChars
        renderToolResultEnvelope("y".repeat(5_000), false, recoveryPolicy(), metadata, "msg#3", 0, ledger)
        assertEquals(budgetBefore, ledger.snapshot().remainingChars)
        assertEquals(protocolBefore, ledger.protocolRemaining())
        assertEquals(0, ledger.recoveryCallsRemaining())
    }

    /** 次数用尽后必须回落：恢复通道有上界，不能变成无限额度。 */
    @Test
    fun `recovery channel falls back to notice after its calls are used up`() {
        val ledger = exhaustedLedger(protocolMessages = 4, recoveryCallsPerRound = 2)
        repeat(2) {
            val ok = renderToolResultEnvelope("z".repeat(4_000), false, recoveryPolicy(), metadata, "msg#4", 0, ledger)
            assertEquals(ToolOutputStrategy.FULL, ok.strategy)
        }
        val third = renderToolResultEnvelope("z".repeat(4_000), false, recoveryPolicy(), metadata, "msg#4", 0, ledger)
        assertTrue("第三次应回落，实际 ${third.text.length}", third.text.length <= MIN_DELIVERY_CHARS)
        assertEquals(0, ledger.recoveryCallsRemaining())
    }

    /** 主预算充足时不走恢复通道，次数不会被白耗。 */
    @Test
    fun `recovery calls are not wasted when main budget is sufficient`() {
        val ledger = newToolOutputLedger(
            historyUsedChars = 0,
            historyBudgetChars = 1_000_000,
            inputChars = 0,
            protocolMessages = 2,
            recoveryCallsPerRound = 2
        )
        val rendered = renderToolResultEnvelope("a".repeat(3_000), false, recoveryPolicy(), metadata, "msg#5", 0, ledger)
        assertEquals(ToolOutputStrategy.FULL, rendered.strategy)
        assertEquals(2, ledger.recoveryCallsRemaining())
    }

    /** 恢复额度受宿主硬上限钳制：工具/插件声明再大也不能突破窗口。 */
    @Test
    fun `recovery allowance is clamped by host cap`() {
        val ledger = exhaustedLedger(recoveryCallsPerRound = 1)
        val policy = ToolOutputPolicy(maxInlineChars = 100_000, recoveryChars = 999_999)
        val rendered = renderToolResultEnvelope("b".repeat(40_000), false, policy, metadata, "msg#6", 0, ledger)
        assertTrue(
            "交付不得超过宿主上限 + 摘要预留，实际 ${rendered.text.length}",
            rendered.text.length <= ToolOutputPolicy.MAX_RECOVERY_CHARS + META_RESERVE_CHARS
        )
    }

    /** 熔断：连续 3 次只剩最短提示后，文案升级为「停止调用工具」。 */
    @Test
    fun `repeated exhaustion upgrades notice to a stop instruction`() {
        val ledger = exhaustedLedger(protocolMessages = 6)
        val text = "c".repeat(5_000)
        val first = renderToolResultEnvelope(text, false, ToolOutputPolicy.DEFAULT, metadata, "msg#7", 0, ledger)
        val second = renderToolResultEnvelope(text, false, ToolOutputPolicy.DEFAULT, metadata, "msg#7", 0, ledger)
        // 阈值前仍给「可用 recall_history 读取」的常规提示，避免一次偶发超长结果就喊停。
        assertFalse(first.text.contains(BREAKER_NOTICE_MARK))
        assertFalse(second.text.contains(BREAKER_NOTICE_MARK))
        assertEquals(2, ledger.exhaustionStreak())

        val third = renderToolResultEnvelope(text, false, ToolOutputPolicy.DEFAULT, metadata, "msg#7", 0, ledger)
        assertEquals(EXHAUSTION_BREAKER_THRESHOLD, ledger.exhaustionStreak())
        assertTrue("第 3 次应触发熔断文案：${third.text}", third.text.contains(BREAKER_NOTICE_MARK))
        assertTrue(third.text.contains("停止调用工具"))
        assertTrue("熔断文案仍须非空且受最短提示额度约束", third.text.length <= MIN_DELIVERY_CHARS)
    }

    /** 一次成功交付把熔断计数清零：模型读到内容后不该继续被喊停。 */
    @Test
    fun `successful delivery resets the exhaustion streak`() {
        val ledger = exhaustedLedger(protocolMessages = 6, recoveryCallsPerRound = 1)
        val text = "d".repeat(5_000)
        repeat(2) { renderToolResultEnvelope(text, false, ToolOutputPolicy.DEFAULT, metadata, "msg#8", 0, ledger) }
        assertEquals(2, ledger.exhaustionStreak())

        renderToolResultEnvelope("e".repeat(3_000), false, recoveryPolicy(), metadata, "msg#9", 0, ledger)
        assertEquals(0, ledger.exhaustionStreak())

        val after = renderToolResultEnvelope(text, false, ToolOutputPolicy.DEFAULT, metadata, "msg#8", 0, ledger)
        assertFalse("计数已清零，不应延续熔断文案", after.text.contains(BREAKER_NOTICE_MARK))
    }

    /** 没有任何恢复工具时，账本不提供恢复次数：旧行为逐字不变。 */
    @Test
    fun `ledger without recovery tools exposes zero recovery calls`() {
        val ledger = newToolOutputLedger(0, 100_000, 0, protocolMessages = 1)
        assertEquals(0, ledger.recoveryCallsRemaining())
        assertEquals(0, ledger.exhaustionStreak())
    }

    /** 默认策略的恢复额度为 0：未声明的工具拿不到任何额外额度。 */
    @Test
    fun `default policy declares no recovery allowance`() {
        assertEquals(0, ToolOutputPolicy.DEFAULT.recoveryChars)
    }

    /**
     * run 级共享计数（1.24.6）：每轮在 executeToolCalls 里新建账本，计数若挂在账本上
     * 跨轮恒归零——一轮只调 1 个工具时永远攒不到熔断阈值，模型于是跨轮反复换招。
     * 传入共享计数后，三轮各一条耗尽必须累计到阈值并触发熔断文案。
     */
    @Test
    fun `shared exhaustion counter accumulates across per-round ledgers`() {
        val shared = java.util.concurrent.atomic.AtomicInteger(0)
        val text = "c".repeat(5_000)
        repeat(EXHAUSTION_BREAKER_THRESHOLD) { round ->
            val ledger = newToolOutputLedger(
                historyUsedChars = 100_000,
                historyBudgetChars = 100_000,
                inputChars = 0,
                protocolMessages = 6,
                sharedExhaustion = shared
            )
            val rendered = renderToolResultEnvelope(text, false, ToolOutputPolicy.DEFAULT, metadata, "msg#10", 0, ledger)
            assertTrue("第 ${round + 1} 轮应落到最短提示", rendered.text.length <= MIN_DELIVERY_CHARS)
            assertEquals("跨轮累计到第 ${round + 1} 轮", round + 1, shared.get())
        }
        // 下一轮（新账本）应直接拿到熔断文案
        val next = newToolOutputLedger(
            historyUsedChars = 100_000,
            historyBudgetChars = 100_000,
            inputChars = 0,
            protocolMessages = 6,
            sharedExhaustion = shared
        )
        val breaker = renderToolResultEnvelope(text, false, ToolOutputPolicy.DEFAULT, metadata, "msg#10", 0, next)
        assertTrue("跨轮累计满阈值后应触发熔断：${breaker.text}", breaker.text.contains(BREAKER_NOTICE_MARK))
    }

    /** 共享计数下，一次正常交付必须把 run 级计数清零（否则后续轮次被误喊停）。 */
    @Test
    fun `shared counter resets after a successful delivery`() {
        val shared = java.util.concurrent.atomic.AtomicInteger(0)
        val text = "c".repeat(5_000)
        repeat(2) {
            val ledger = newToolOutputLedger(100_000, 100_000, 0, protocolMessages = 6, sharedExhaustion = shared)
            renderToolResultEnvelope(text, false, ToolOutputPolicy.DEFAULT, metadata, "msg#11", 0, ledger)
        }
        assertEquals(2, shared.get())
        val recovery = newToolOutputLedger(
            historyUsedChars = 100_000,
            historyBudgetChars = 100_000,
            inputChars = 0,
            protocolMessages = 6,
            recoveryCallsPerRound = RECOVERY_CALLS_PER_ROUND,
            sharedExhaustion = shared
        )
        renderToolResultEnvelope("e".repeat(3_000), false, recoveryPolicy(), metadata, "msg#12", 0, recovery)
        assertEquals("正常交付必须清零 run 级计数", 0, shared.get())
    }
}
