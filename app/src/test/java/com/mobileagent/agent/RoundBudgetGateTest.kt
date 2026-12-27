package com.mobileagent.agent

import com.mobileagent.data.stats.BudgetLimits
import com.mobileagent.data.stats.StatsSummary
import com.mobileagent.model.AppSettings
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [RoundBudgetGate] 的独立回归网（1.23.50 从 `AgentRunner.run` 抽出时补）。
 *
 * 抽出前这三段判定只能靠 `run()` 的集成测试间接命中：出错时表现为「某次任务莫名不
 * 发请求」或「预算提示不出现」，定位要一路翻到 `run()` 的循环体里。这里直测四条口径：
 *
 * 1. 顺序：每日/会话/费用 → 子任务硬停 → 团队预留，任一段判停立即返回；
 * 2. 来源：[Decision.stopIsSubTaskBudget] 必须能区分「子任务预算停了」与「用户侧上限停了」，
 *    只有前者才回传 `onBudgetStop`——把用户的每日限额报成成员失败是错的；
 * 3. 频率：80% 提示同一会话只插一次，且**未达阈值的那一轮不得把会话标记成已提示**；
 * 4. 观测：[Decision.traceRequestId] 在预算拒绝时为空串、其余路径非空，本轮全部尝试共享。
 */
class RoundBudgetGateTest {

    // ---- 夹具 ----

    /** 记录型预留门：按脚本批准/拒绝，并统计调用次数。 */
    private class ScriptedGate(
        private val grant: (Int) -> BudgetReservation
    ) : BudgetGate {
        var acquireCount = 0
        var lastRequested = 0

        override fun tryAcquire(estimatedTokens: Int): BudgetReservation {
            acquireCount++
            lastRequested = estimatedTokens
            return grant(estimatedTokens)
        }

        override fun settle(reservationId: Long, promptTokens: Int, completionTokens: Int, estimated: Boolean) = Unit

        override fun release(reservationId: Long) = Unit

        override fun reservedInFlight(): Int = 0
    }

    /** 批准全部申请。 */
    private fun approvingGate(): ScriptedGate =
        ScriptedGate { requested -> BudgetReservation(id = 1L, requestedTokens = requested, grantedTokens = requested) }

    private val texts = AgentTexts.Default

    private fun ledger(gate: BudgetGate? = null) = BudgetLedger(texts, gate, memberOutputBudget = 0)

    /** 今日用量：只关心 token 分项，其余字段填 0。 */
    private fun usage(prompt: Long = 0, completion: Long = 0) = StatsSummary(
        promptTokens = prompt,
        completionTokens = completion,
        cachedTokens = 0,
        requests = 1,
        retries = 0,
        okCount = 1,
        failedCount = 0
    )

    /** 不做任何预算停止的信号。 */
    private fun noStopSignal(): () -> String? = { null }

    // ---- 1. 全不设上限：整段跳过，一次 DB 回调都不该发生 ----

    @Test
    fun `三个上限全为 0 时既不读用量也不提示`() = runBlocking {
        var todayCalls = 0
        var sessionCalls = 0
        val gate = RoundBudgetGate(
            warnedSessions = mutableSetOf(),
            ledger = ledger(),
            stopSignal = noStopSignal(),
            todayUsage = { todayCalls++; usage() },
            sessionUsage = { sessionCalls++; 0L }
        )

        val decision = gate.enter(
            settings = AppSettings(dailyTokenLimit = 0, sessionTokenLimit = 0, dailyCostLimitUsd = 0.0),
            sessionId = 1L,
            inputEstimate = 100,
            modelOutputCeiling = null,
            consumedOutputTokens = 0,
            wrapUpInjected = false
        )

        assertEquals("不限预算时不该多两次 DB 读，否则每轮都白付一次查询", 0, todayCalls)
        assertEquals("不限预算时不该多两次 DB 读，否则每轮都白付一次查询", 0, sessionCalls)
        assertNull("不限预算不得插提示", decision.warningNotice)
        assertNull("不限预算不得判停", decision.stopNotice)
        assertFalse("用户侧上限没触发，不能标记成子任务预算停止", decision.stopIsSubTaskBudget)
    }

    // ---- 2~4. 三种用户侧上限：都要判停，且都不能被当成子任务预算停止 ----

    @Test
    fun `每日 token 超限时判停且不占用 trace id`() = runBlocking {
        val gate = RoundBudgetGate(
            warnedSessions = mutableSetOf(),
            ledger = ledger(),
            stopSignal = noStopSignal(),
            todayUsage = { usage(prompt = 2_000) },
            sessionUsage = { 0L }
        )

        val decision = gate.enter(
            settings = AppSettings(dailyTokenLimit = 1_000),
            sessionId = 1L,
            inputEstimate = 100,
            modelOutputCeiling = null,
            consumedOutputTokens = 0,
            wrapUpInjected = false
        )

        val notice = decision.stopNotice
        assertNotNull("今日已用 2000 超过上限 1000，必须判停", notice)
        assertTrue(
            "提示必须点名是「今日 Token」这一维，否则用户不知道该去改哪个上限：$notice",
            notice!!.contains("今日 Token 预算已用完")
        )
        assertFalse("每日上限是用户侧限制，不能报成成员预算停止", decision.stopIsSubTaskBudget)
        assertNull("判停时不得给出输出上限", decision.outputCap)
        assertEquals(
            "预算拒绝发生在生成 trace id 之前，快照链必须留空（构造顺序是有意的）",
            "",
            decision.traceRequestId
        )
    }

    @Test
    fun `会话 token 超限时判停并点名会话维度`() = runBlocking {
        val gate = RoundBudgetGate(
            warnedSessions = mutableSetOf(),
            ledger = ledger(),
            stopSignal = noStopSignal(),
            todayUsage = { usage() },
            sessionUsage = { 5_000L }
        )

        val decision = gate.enter(
            settings = AppSettings(sessionTokenLimit = 1_000),
            sessionId = 1L,
            inputEstimate = 100,
            modelOutputCeiling = null,
            consumedOutputTokens = 0,
            wrapUpInjected = false
        )

        val notice = decision.stopNotice
        assertNotNull("本会话已用 5000 超过上限 1000，必须判停", notice)
        assertTrue("提示必须点名「本会话」，与日限区分：$notice", notice!!.contains("本会话"))
        assertFalse("会话上限同样是用户侧限制", decision.stopIsSubTaskBudget)
    }

    @Test
    fun `每日费用超限时判停并给出美元口径`() = runBlocking {
        val gate = RoundBudgetGate(
            warnedSessions = mutableSetOf(),
            ledger = ledger(),
            stopSignal = noStopSignal(),
            // 100 万输入 token × $1/M = $1.00，超过 $0.5 上限。
            todayUsage = { usage(prompt = 1_000_000) },
            sessionUsage = { 0L }
        )

        val decision = gate.enter(
            settings = AppSettings(
                dailyCostLimitUsd = 0.5,
                inputPricePerM = 1.0,
                outputPricePerM = 0.0
            ),
            sessionId = 1L,
            inputEstimate = 100,
            modelOutputCeiling = null,
            consumedOutputTokens = 0,
            wrapUpInjected = false
        )

        val notice = decision.stopNotice
        assertNotNull("已花 \$1.00 超过上限 \$0.5，必须判停", notice)
        assertTrue(
            "费用维度的提示必须带 \$ 数字，用户才知道该改单价还是改上限：$notice",
            notice!!.contains("今日费用已达上限")
        )
        assertFalse("费用上限是用户侧限制", decision.stopIsSubTaskBudget)
    }

    @Test
    fun `未配单价时费用维度不生效`() = runBlocking {
        val gate = RoundBudgetGate(
            warnedSessions = mutableSetOf(),
            ledger = ledger(),
            stopSignal = noStopSignal(),
            // token 用量很大，但两个单价都是 0：TokenStats.estimateCost 返回 null，按 $0 计。
            todayUsage = { usage(prompt = 10_000_000) },
            sessionUsage = { 0L }
        )

        val decision = gate.enter(
            settings = AppSettings(
                dailyCostLimitUsd = 0.5,
                inputPricePerM = 0.0,
                outputPricePerM = 0.0
            ),
            sessionId = 1L,
            inputEstimate = 100,
            modelOutputCeiling = null,
            consumedOutputTokens = 0,
            wrapUpInjected = false
        )

        assertNull(
            "没配单价就只能按 \$0 算，宁可配了单价才拦，也不要用猜测的单价把正常任务掐掉",
            decision.stopNotice
        )
    }

    // ---- 5~7. 80% 提示：只提醒不拦截、同会话一次、未达阈值不消耗标记 ----

    @Test
    fun `达到八成时给一次提示且不拦截`() = runBlocking {
        val gate = RoundBudgetGate(
            warnedSessions = mutableSetOf(),
            ledger = ledger(),
            stopSignal = noStopSignal(),
            todayUsage = { usage(prompt = 800) },
            sessionUsage = { 0L }
        )

        val decision = gate.enter(
            settings = AppSettings(dailyTokenLimit = 1_000),
            sessionId = 1L,
            inputEstimate = 100,
            modelOutputCeiling = null,
            consumedOutputTokens = 0,
            wrapUpInjected = false
        )

        val warning = decision.warningNotice
        assertNotNull("已用 800/1000 = 80%，必须提示", warning)
        assertTrue("提示要给出用量与上限的对比：$warning", warning!!.contains("今日 Token 用量已达"))
        assertNull("80% 只提醒不拦截，本轮仍要发请求", decision.stopNotice)
    }

    @Test
    fun `同一会话的八成提示只出现一次`() = runBlocking {
        val warned = mutableSetOf<Long>()
        fun newGate() = RoundBudgetGate(
            warnedSessions = warned,
            ledger = ledger(),
            stopSignal = noStopSignal(),
            todayUsage = { usage(prompt = 800) },
            sessionUsage = { 0L }
        )
        val settings = AppSettings(dailyTokenLimit = 1_000)

        val first = newGate().enter(settings, 1L, 100, null, 0, false)
        val second = newGate().enter(settings, 1L, 100, null, 0, false)
        val other = newGate().enter(settings, 2L, 100, null, 0, false)

        assertNotNull("第一次必须提示", first.warningNotice)
        assertNull("同一会话第二次不该再刷一条同样的提醒", second.warningNotice)
        assertNotNull("换一个会话是新的提示对象，应重新提示", other.warningNotice)
    }

    @Test
    fun `未达八成的那一轮不消耗提示机会`() = runBlocking {
        val warned = mutableSetOf<Long>()
        fun newGate() = RoundBudgetGate(
            warnedSessions = warned,
            ledger = ledger(),
            stopSignal = noStopSignal(),
            todayUsage = { usage(prompt = 800) },
            sessionUsage = { 0L }
        )
        val settings = AppSettings(dailyTokenLimit = 1_000)
        // 先跑一轮用量只有 100（远未达 80%），再跑到 800。
        val below = RoundBudgetGate(
            warnedSessions = warned,
            ledger = ledger(),
            stopSignal = noStopSignal(),
            todayUsage = { usage(prompt = 100) },
            sessionUsage = { 0L }
        ).enter(settings, 1L, 100, null, 0, false)
        assertNull("100/1000 远未达阈值，不该提示", below.warningNotice)

        val after = newGate().enter(settings, 1L, 100, null, 0, false)
        assertNotNull(
            "顺序写反（先 add 再判 shouldWarn）会让未达阈值的那一轮占掉唯一一次提示机会，" +
                "之后再也不会提示。这里必须还能提示",
            after.warningNotice
        )
    }

    // ---- 8~9. 子任务层面：硬停信号优先于预留，且来源要标记正确 ----

    @Test
    fun `子任务硬停信号命中时不走预留`() = runBlocking {
        val gate = ScriptedGate { requested ->
            BudgetReservation(id = 1L, requestedTokens = requested, grantedTokens = requested)
        }
        val budgetGate = RoundBudgetGate(
            warnedSessions = mutableSetOf(),
            ledger = ledger(gate),
            stopSignal = { "子任务额度已被上层判停" },
            todayUsage = { usage() },
            sessionUsage = { 0L }
        )

        val decision = budgetGate.enter(
            settings = AppSettings(),
            sessionId = 1L,
            inputEstimate = 100,
            modelOutputCeiling = null,
            consumedOutputTokens = 0,
            wrapUpInjected = false
        )

        assertEquals("硬停信号必须原样透传给调用方落库", "子任务额度已被上层判停", decision.stopNotice)
        assertTrue("硬停来自子任务层面，要回传 onBudgetStop", decision.stopIsSubTaskBudget)
        assertEquals(
            "已经判停就不该再去团队账本抢额度，否则白占一份预留",
            0,
            gate.acquireCount
        )
        assertNull("判停时不给输出上限", decision.outputCap)
    }

    @Test
    fun `团队账本拒绝时标记为子任务预算停止`() = runBlocking {
        val gate = ScriptedGate { requested ->
            BudgetReservation.denied(requested, "team_exhausted")
        }
        val budgetGate = RoundBudgetGate(
            warnedSessions = mutableSetOf(),
            ledger = ledger(gate),
            stopSignal = noStopSignal(),
            todayUsage = { usage() },
            sessionUsage = { 0L }
        )

        val decision = budgetGate.enter(
            settings = AppSettings(),
            sessionId = 1L,
            inputEstimate = 100,
            modelOutputCeiling = null,
            consumedOutputTokens = 0,
            wrapUpInjected = false
        )

        assertEquals(
            "拒绝原因要原样进提示，否则用户/开发者都看不出是团队额度问题",
            texts.teamBudgetDenied("team_exhausted"),
            decision.stopNotice
        )
        assertTrue("预留被拒属于子任务层面判停，要回传 onBudgetStop", decision.stopIsSubTaskBudget)
        assertNull("没占到额度就没有输出上限", decision.outputCap)
        assertEquals("预留被拒也要有快照链 id 便于关联诊断", 1, gate.acquireCount)
    }

    // ---- 10. 正常路径 ----

    @Test
    fun `预算充足时放行并给出输出上限与快照链 id`() = runBlocking {
        val gate = ScriptedGate { requested ->
            BudgetReservation(id = 1L, requestedTokens = requested, grantedTokens = requested)
        }
        val budgetGate = RoundBudgetGate(
            warnedSessions = mutableSetOf(),
            ledger = ledger(gate),
            stopSignal = noStopSignal(),
            todayUsage = { usage() },
            sessionUsage = { 0L }
        )

        val decision = budgetGate.enter(
            settings = AppSettings(),
            sessionId = 1L,
            inputEstimate = 1_000,
            modelOutputCeiling = 4_096,
            consumedOutputTokens = 0,
            wrapUpInjected = false
        )

        assertNull("一切正常不得判停", decision.stopNotice)
        assertFalse("正常放行不能被标记成预算停止", decision.stopIsSubTaskBudget)
        assertEquals("输出上限按申请时的模型上限收敛", 4_096, decision.outputCap)
        assertTrue(
            "放行路径必须给出快照链 id，本轮重试/换模型/降级重发都要共享它",
            decision.traceRequestId.isNotEmpty()
        )
    }

    @Test
    fun `每日预算通过但团队拒绝时来源标记与用户侧上限相反`() = runBlocking {
        // 与「每日 token 超限」用例对照：同样都是「本轮不发请求」，但来源不同，
        // 上层据此决定要不要把成员标成预算停止。这一对断言是本类存在的核心理由。
        val userLimit = RoundBudgetGate(
            warnedSessions = mutableSetOf(),
            ledger = ledger(),
            stopSignal = noStopSignal(),
            todayUsage = { usage(prompt = 2_000) },
            sessionUsage = { 0L }
        ).enter(AppSettings(dailyTokenLimit = 1_000), 1L, 100, null, 0, false)

        val teamDenied = RoundBudgetGate(
            warnedSessions = mutableSetOf(),
            ledger = ledger(ScriptedGate { r -> BudgetReservation.denied(r, "no_room") }),
            stopSignal = noStopSignal(),
            todayUsage = { usage() },
            sessionUsage = { 0L }
        ).enter(AppSettings(), 1L, 100, null, 0, false)

        assertNotNull(userLimit.stopNotice)
        assertNotNull(teamDenied.stopNotice)
        assertFalse("用户侧上限停了 → 不算成员预算停止", userLimit.stopIsSubTaskBudget)
        assertTrue("团队预留被拒 → 算成员预算停止", teamDenied.stopIsSubTaskBudget)
    }
}
