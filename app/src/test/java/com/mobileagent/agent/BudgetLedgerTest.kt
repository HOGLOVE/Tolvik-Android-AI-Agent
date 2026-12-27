package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [BudgetLedger] 的等价性测试（1.23.43 从 AgentRunner.run 抽出时的回归网）。
 *
 * 覆盖抽取前只能靠 `run()` 集成测试间接命中的四条口径：
 * 1. 申请多少（输入估算 + 计划输出 + 安全余量）；
 * 2. 批多少（gate 批准 ∩ 成员剩余 ∩ 模型上限）；
 * 3. 批不够怎么办（低于最小请求量必须释放并硬停）；
 * 4. 失败算不算消耗（未发送释放、已发送保守入账）。
 */
class BudgetLedgerTest {

    private val texts = AgentTexts.Default

    /** 记录型预留门：按脚本返回预留结果，记录 settle/release。 */
    private class ScriptedGate(
        private val inFlight: Int = 0,
        private val grant: (Int) -> BudgetReservation
    ) : BudgetGate {
        val settled = mutableListOf<Triple<Long, Int, Int>>()
        val settleEstimated = mutableListOf<Boolean>()
        val released = mutableListOf<Long>()
        var lastRequested = 0

        override fun tryAcquire(estimatedTokens: Int): BudgetReservation {
            lastRequested = estimatedTokens
            return grant(estimatedTokens)
        }

        override fun settle(reservationId: Long, promptTokens: Int, completionTokens: Int, estimated: Boolean) {
            settled.add(Triple(reservationId, promptTokens, completionTokens))
            settleEstimated.add(estimated)
        }

        override fun release(reservationId: Long) {
            released.add(reservationId)
        }

        override fun reservedInFlight(): Int = inFlight
    }

    @Test
    fun `无预算约束时既不预留也不设输出上限`() {
        val ledger = BudgetLedger(texts, gate = null, memberOutputBudget = 0)
        ledger.reserve(1_000, modelOutputCeiling = 4_096, consumedOutputTokens = 0, wrapUpInjected = false, traceRequestId = "")

        assertNull("不限预算必须省略 max_tokens（旧行为）", ledger.outputCap)
        assertNull(ledger.stopNotice)
        assertEquals(0L, ledger.reservationId)
    }

    @Test
    fun `无团队门但有成员预算时上限等于剩余额度`() {
        val ledger = BudgetLedger(texts, gate = null, memberOutputBudget = 10_000)
        ledger.reserve(1_000, modelOutputCeiling = null, consumedOutputTokens = 4_000, wrapUpInjected = false, traceRequestId = "")

        assertEquals(6_000, ledger.outputCap)
        assertNull(ledger.stopNotice)
    }

    @Test
    fun `成员额度耗尽但未软收尾时保留一次收尾额度`() {
        val ledger = BudgetLedger(texts, gate = null, memberOutputBudget = 1_000)
        ledger.reserve(1_000, modelOutputCeiling = null, consumedOutputTokens = 1_000, wrapUpInjected = false, traceRequestId = "")

        assertEquals(WRAP_UP_OUTPUT_ALLOWANCE_TOKENS, ledger.outputCap)
    }

    @Test
    fun `成员额度耗尽且已软收尾时硬停`() {
        val ledger = BudgetLedger(texts, gate = null, memberOutputBudget = 1_000)
        ledger.reserve(1_000, modelOutputCeiling = null, consumedOutputTokens = 1_000, wrapUpInjected = true, traceRequestId = "")

        assertNull(ledger.outputCap)
        assertEquals(texts.outputBudgetExhausted(1_000), ledger.stopNotice)
    }

    @Test
    fun `申请额等于输入估算加计划输出加安全余量`() {
        val gate = ScriptedGate { requested ->
            BudgetReservation(id = 7L, requestedTokens = requested, grantedTokens = requested)
        }
        val ledger = BudgetLedger(texts, gate, memberOutputBudget = 0)
        ledger.reserve(2_000, modelOutputCeiling = 4_096, consumedOutputTokens = 0, wrapUpInjected = false, traceRequestId = "")

        assertEquals(2_000 + 4_096 + RESERVATION_SAFETY_MARGIN_TOKENS, gate.lastRequested)
        assertEquals(gate.lastRequested, ledger.requestedTokens)
        assertEquals(gate.lastRequested, ledger.grantedTokens)
        assertEquals(4_096, ledger.outputCap)
    }

    @Test
    fun `模型上限与默认计划值取小`() {
        val gate = ScriptedGate { requested ->
            BudgetReservation(id = 7L, requestedTokens = requested, grantedTokens = requested)
        }
        val ledger = BudgetLedger(texts, gate, memberOutputBudget = 0)
        // 模型未声明上限时按显式默认 8192 计划。
        ledger.reserve(0, modelOutputCeiling = null, consumedOutputTokens = 0, wrapUpInjected = false, traceRequestId = "")
        assertEquals(RequestBudget.DEFAULT_OUTPUT_RESERVE, ledger.outputCap)
        assertEquals(RequestBudget.DEFAULT_OUTPUT_RESERVE + RESERVATION_SAFETY_MARGIN_TOKENS, gate.lastRequested)
    }

    @Test
    fun `批准额度小于申请时输出上限按批准收敛`() {
        val gate = ScriptedGate { requested ->
            BudgetReservation(id = 9L, requestedTokens = requested, grantedTokens = 5_000)
        }
        val ledger = BudgetLedger(texts, gate, memberOutputBudget = 0)
        ledger.reserve(3_000, modelOutputCeiling = 4_096, consumedOutputTokens = 0, wrapUpInjected = false, traceRequestId = "")

        // 批准 5000 - 输入 3000 = 2000 可用输出，小于计划的 4096。
        assertEquals(2_000, ledger.outputCap)
        assertEquals(9L, ledger.reservationId)
    }

    @Test
    fun `拒绝时给出原因且不占预留`() {
        val gate = ScriptedGate { requested ->
            BudgetReservation.denied(requested, "team_exhausted")
        }
        val ledger = BudgetLedger(texts, gate, memberOutputBudget = 0)
        ledger.reserve(1_000, modelOutputCeiling = null, consumedOutputTokens = 0, wrapUpInjected = false, traceRequestId = "")

        assertEquals(0L, ledger.reservationId)
        assertNull(ledger.outputCap)
        assertEquals(texts.teamBudgetDenied("team_exhausted"), ledger.stopNotice)
        assertEquals(1_000 + RequestBudget.DEFAULT_OUTPUT_RESERVE + RESERVATION_SAFETY_MARGIN_TOKENS, ledger.requestedTokens)
    }

    @Test
    fun `批准额度低于最小请求量时释放并硬停`() {
        val gate = ScriptedGate { requested ->
            BudgetReservation(id = 11L, requestedTokens = requested, grantedTokens = 1)
        }
        val ledger = BudgetLedger(texts, gate, memberOutputBudget = 0)
        ledger.reserve(1_000, modelOutputCeiling = null, consumedOutputTokens = 0, wrapUpInjected = false, traceRequestId = "")

        assertEquals("必须释放刚占的预留", listOf(11L), gate.released)
        assertEquals("释放后不得留下可结算的 id", 0L, ledger.reservationId)
        assertNull(ledger.outputCap)
        assertEquals(texts.teamBudgetGrantTooSmall(1), ledger.stopNotice)
    }

    @Test
    fun `结算只发生一次`() {
        val gate = ScriptedGate { requested ->
            BudgetReservation(id = 3L, requestedTokens = requested, grantedTokens = requested)
        }
        val ledger = BudgetLedger(texts, gate, memberOutputBudget = 0)
        ledger.reserve(1_000, modelOutputCeiling = null, consumedOutputTokens = 0, wrapUpInjected = false, traceRequestId = "")
        ledger.settle(1_200, 300, estimated = false, traceRequestId = "")
        ledger.settle(1_200, 300, estimated = false, traceRequestId = "")

        assertEquals("同一预留不得重复扣费", 1, gate.settled.size)
        assertEquals(Triple(3L, 1_200, 300), gate.settled.single())
        assertEquals(listOf(false), gate.settleEstimated)
    }

    @Test
    fun `失败但已发送时按估算入账而不是释放`() {
        val gate = ScriptedGate { requested ->
            BudgetReservation(id = 5L, requestedTokens = requested, grantedTokens = requested)
        }
        val ledger = BudgetLedger(texts, gate, memberOutputBudget = 0)
        ledger.reserve(1_000, modelOutputCeiling = null, consumedOutputTokens = 0, wrapUpInjected = false, traceRequestId = "")
        ledger.settleAfterFailure(1_500, 200, traceRequestId = "", releaseReason = "request_failed")

        assertTrue("已发送的尝试不能当零消耗", gate.released.isEmpty())
        assertEquals(1, gate.settled.size)
        assertEquals("估算入账必须标记 estimated", listOf(true), gate.settleEstimated)
        assertEquals(0L, ledger.reservationId)
    }

    @Test
    fun `失败且未发送时释放全部预留`() {
        val gate = ScriptedGate { requested ->
            BudgetReservation(id = 5L, requestedTokens = requested, grantedTokens = requested)
        }
        val ledger = BudgetLedger(texts, gate, memberOutputBudget = 0)
        ledger.reserve(1_000, modelOutputCeiling = null, consumedOutputTokens = 0, wrapUpInjected = false, traceRequestId = "")
        ledger.settleAfterFailure(0, 0, traceRequestId = "", releaseReason = "failed_before_send")

        assertEquals(listOf(5L), gate.released)
        assertTrue(gate.settled.isEmpty())
        assertEquals(0L, ledger.reservationId)
    }

    @Test
    fun `每轮预留重置上一轮的观测值与停止说明`() {
        var grantTokens = 0
        val gate = ScriptedGate { requested ->
            if (grantTokens == 0) {
                BudgetReservation.denied(requested, "first_denied")
            } else {
                BudgetReservation(id = 2L, requestedTokens = requested, grantedTokens = grantTokens)
            }
        }
        val ledger = BudgetLedger(texts, gate, memberOutputBudget = 0)
        ledger.reserve(100, modelOutputCeiling = 4_096, consumedOutputTokens = 0, wrapUpInjected = false, traceRequestId = "")
        assertEquals(texts.teamBudgetDenied("first_denied"), ledger.stopNotice)

        grantTokens = 100_000
        ledger.reserve(100, modelOutputCeiling = 4_096, consumedOutputTokens = 0, wrapUpInjected = false, traceRequestId = "")
        assertNull("上一轮的拒绝不得残留", ledger.stopNotice)
        assertEquals(4_096, ledger.outputCap)
    }
}
