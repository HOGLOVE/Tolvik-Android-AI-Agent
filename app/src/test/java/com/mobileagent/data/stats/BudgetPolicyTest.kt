package com.mobileagent.data.stats

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [BudgetPolicy] 的纯函数测试（1.21.52）。
 *
 * 覆盖三类判定：上限为 0 的「不限」语义、两个维度各自与同时超限、
 * 以及「刚好用满不算超」这条容易写反的边界。
 */
class BudgetPolicyTest {

    // ---- ① 全 0 不限 ----

    @Test
    fun `both limits zero means unlimited`() {
        val limits = BudgetLimits(dailyTokens = 0, sessionTokens = 0)
        assertTrue(limits.isUnlimited)
        // 用量再大也不拦：0 是「没配」，不是「额度为零」。
        assertEquals(BudgetVerdict.OK, BudgetPolicy.evaluate(999_999_999L, 999_999_999L, limits))
        assertFalse(BudgetPolicy.shouldWarn(999_999_999L, limits))
    }

    @Test
    fun `zero limit on one axis does not constrain that axis`() {
        // 只配了日限：会话用掉多少都不算超。
        val limits = BudgetLimits(dailyTokens = 1_000, sessionTokens = 0)
        assertEquals(
            BudgetVerdict.OK,
            BudgetPolicy.evaluate(usedToday = 10, usedThisSession = 9_999_999L, limits = limits)
        )
    }

    // ---- ② 仅日限超 ----

    @Test
    fun `daily limit exceeded`() {
        val limits = BudgetLimits(dailyTokens = 1_000, sessionTokens = 0)
        assertEquals(
            BudgetVerdict.DAILY_EXCEEDED,
            BudgetPolicy.evaluate(usedToday = 1_001, usedThisSession = 0, limits = limits)
        )
    }

    // ---- ③ 仅会话限超 ----

    @Test
    fun `session limit exceeded`() {
        val limits = BudgetLimits(dailyTokens = 0, sessionTokens = 500)
        assertEquals(
            BudgetVerdict.SESSION_EXCEEDED,
            BudgetPolicy.evaluate(usedToday = 0, usedThisSession = 501, limits = limits)
        )
    }

    // ---- ④ 双超 ----

    @Test
    fun `both limits exceeded`() {
        val limits = BudgetLimits(dailyTokens = 1_000, sessionTokens = 500)
        assertEquals(
            BudgetVerdict.BOTH_EXCEEDED,
            BudgetPolicy.evaluate(usedToday = 1_001, usedThisSession = 501, limits = limits)
        )
    }

    @Test
    fun `both limits configured but only daily hit`() {
        // 两个都配了，但只有日限被突破 → 仍然是 DAILY_EXCEEDED，不能说成 BOTH。
        val limits = BudgetLimits(dailyTokens = 1_000, sessionTokens = 500)
        assertEquals(
            BudgetVerdict.DAILY_EXCEEDED,
            BudgetPolicy.evaluate(usedToday = 1_001, usedThisSession = 10, limits = limits)
        )
    }

    // ---- ⑤ 边界：等于上限不算超 ----

    @Test
    fun `usage exactly at limit is not exceeded`() {
        val limits = BudgetLimits(dailyTokens = 1_000, sessionTokens = 500)
        // 刚好用满：下一次请求仍放行（判定口径是「已经花超了」才拦）。
        assertEquals(
            BudgetVerdict.OK,
            BudgetPolicy.evaluate(usedToday = 1_000, usedThisSession = 500, limits = limits)
        )
        // 再多 1 个 token 才算超。
        assertEquals(
            BudgetVerdict.BOTH_EXCEEDED,
            BudgetPolicy.evaluate(usedToday = 1_001, usedThisSession = 501, limits = limits)
        )
    }

    @Test
    fun `zero usage never exceeds a configured limit`() {
        val limits = BudgetLimits(dailyTokens = 1, sessionTokens = 1)
        assertEquals(BudgetVerdict.OK, BudgetPolicy.evaluate(0, 0, limits))
    }

    // ---- ⑥ shouldWarn 的 80% 边界 ----

    @Test
    fun `warn fires exactly at eighty percent`() {
        val limits = BudgetLimits(dailyTokens = 1_000, sessionTokens = 0)
        assertFalse(BudgetPolicy.shouldWarn(799, limits))
        assertTrue(BudgetPolicy.shouldWarn(800, limits))
        assertTrue(BudgetPolicy.shouldWarn(1_000, limits))
    }

    @Test
    fun `warn threshold respects custom ratio`() {
        val limits = BudgetLimits(dailyTokens = 1_000, sessionTokens = 0)
        assertTrue(BudgetPolicy.shouldWarn(500, limits, warnRatio = 0.5))
        assertFalse(BudgetPolicy.shouldWarn(499, limits, warnRatio = 0.5))
    }

    @Test
    fun `warn is disabled without daily limit or with non-positive ratio`() {
        // 只有会话限：日限是 0，shouldWarn 恒 false（会话中途不打扰）。
        assertFalse(BudgetPolicy.shouldWarn(9_999, BudgetLimits(0, 100)))
        // 比例 <= 0 视为关掉提示。
        assertFalse(BudgetPolicy.shouldWarn(999, BudgetLimits(1_000, 0), warnRatio = 0.0))
    }

    @Test
    fun `warn uses floor for odd limits`() {
        // 1000 * 0.8 的浮点结果必须落成整数阈值：999 的 80% = 799.2 → 799。
        val limits = BudgetLimits(dailyTokens = 999, sessionTokens = 0)
        assertFalse(BudgetPolicy.shouldWarn(798, limits))
        assertTrue(BudgetPolicy.shouldWarn(799, limits))
    }

    // ---- ⑦ formatUsage 大数字 ----

    @Test
    fun `formatUsage compresses large numbers`() {
        assertEquals("1.2M / 2.0M", BudgetPolicy.formatUsage(1_234_567, 2_000_000))
        assertEquals("1.2k / 3.5k", BudgetPolicy.formatUsage(1_234, 3_456))
        assertEquals("999 / 1.0k", BudgetPolicy.formatUsage(999, 1_000))
    }

    @Test
    fun `formatUsage omits limit when unlimited`() {
        // 上限 0 = 不限：纯函数只给数字，「不限」两个字由 UI 层按语言拼。
        assertEquals("12.3k", BudgetPolicy.formatUsage(12_345, 0))
        assertEquals("0", BudgetPolicy.formatUsage(0, 0))
    }

    @Test
    fun `formatTokens handles boundary values`() {
        assertEquals("0", BudgetPolicy.formatTokens(0))
        assertEquals("999", BudgetPolicy.formatTokens(999))
        assertEquals("1.0k", BudgetPolicy.formatTokens(1_000))
        assertEquals("1.0M", BudgetPolicy.formatTokens(1_000_000))
        // 负数按 0 处理（用量不可能是负的，防御坏数据）
        assertEquals("0", BudgetPolicy.formatTokens(-5))
    }

    // ---- 输入解析（设置页复用） ----

    @Test
    fun `parseLimitInput treats empty as unlimited`() {
        assertEquals(0L, BudgetPolicy.parseLimitInput(""))
        assertEquals(0L, BudgetPolicy.parseLimitInput("   "))
        assertEquals(0L, BudgetPolicy.parseLimitInput("0"))
    }

    @Test
    fun `parseLimitInput tolerates separators`() {
        assertEquals(100_000L, BudgetPolicy.parseLimitInput("100_000"))
        assertEquals(100_000L, BudgetPolicy.parseLimitInput("100,000"))
        assertEquals(100_000L, BudgetPolicy.parseLimitInput("100，000"))
        assertEquals(100_000L, BudgetPolicy.parseLimitInput(" 100 000 "))
    }

    @Test
    fun `parseLimitInput rejects invalid input`() {
        assertNull(BudgetPolicy.parseLimitInput("-1"))
        assertNull(BudgetPolicy.parseLimitInput("12k"))
        assertNull(BudgetPolicy.parseLimitInput("abc"))
        assertNull(BudgetPolicy.parseLimitInput("1.5"))
        // 超出可接受范围（防手滑多打几位）
        assertNull(BudgetPolicy.parseLimitInput("999999999999999"))
    }

    // ---- ⑥ 费用上限（1.23.44）----

    @Test
    fun `cost cap alone is not unlimited`() {
        val limits = BudgetLimits(dailyCostUsd = 2.0)
        assertFalse(limits.isUnlimited)
        assertEquals(BudgetVerdict.OK, BudgetPolicy.evaluate(0, 0, limits, usedCostUsd = 1.99))
        assertEquals(
            BudgetVerdict.DAILY_COST_EXCEEDED,
            BudgetPolicy.evaluate(0, 0, limits, usedCostUsd = 2.01)
        )
    }

    @Test
    fun `cost exactly at cap does not block`() {
        // 与 token 同口径：刚好用满不算超，超过才算。
        val limits = BudgetLimits(dailyCostUsd = 2.0)
        assertEquals(BudgetVerdict.OK, BudgetPolicy.evaluate(0, 0, limits, usedCostUsd = 2.0))
    }

    @Test
    fun `token overrun is reported before cost overrun`() {
        // 费用由 token 折算而来，同时超时先报更硬的 token 口径。
        val limits = BudgetLimits(dailyTokens = 100, dailyCostUsd = 1.0)
        assertEquals(BudgetVerdict.DAILY_EXCEEDED, BudgetPolicy.evaluate(101, 0, limits, 5.0))
    }

    @Test
    fun `session plus cost overrun reports both`() {
        val limits = BudgetLimits(sessionTokens = 100, dailyCostUsd = 1.0)
        assertEquals(BudgetVerdict.BOTH_EXCEEDED, BudgetPolicy.evaluate(0, 101, limits, 2.0))
    }

    @Test
    fun `shouldWarnCost needs a configured cost cap`() {
        assertFalse(BudgetPolicy.shouldWarnCost(10.0, BudgetLimits()))
        assertTrue(BudgetPolicy.shouldWarnCost(1.6, BudgetLimits(dailyCostUsd = 2.0)))
        assertFalse(BudgetPolicy.shouldWarnCost(1.5, BudgetLimits(dailyCostUsd = 2.0)))
        // 比例非正 = 关掉提示
        assertFalse(BudgetPolicy.shouldWarnCost(2.0, BudgetLimits(dailyCostUsd = 2.0), warnRatio = 0.0))
    }

    @Test
    fun `formatUsd keeps small amounts readable`() {
        assertEquals("$0.0042", BudgetPolicy.formatUsd(0.0042))
        assertEquals("$1.23", BudgetPolicy.formatUsd(1.234))
        assertEquals("$0.00", BudgetPolicy.formatUsd(0.0))
        assertEquals("$0.00", BudgetPolicy.formatUsd(-1.0))
    }

    @Test
    fun `parseCostInput accepts decimals and blank`() {
        assertEquals(0.0, BudgetPolicy.parseCostInput("")!!, 1e-9)
        assertEquals(0.0, BudgetPolicy.parseCostInput("   ")!!, 1e-9)
        assertEquals(2.0, BudgetPolicy.parseCostInput("2")!!, 1e-9)
        assertEquals(2.5, BudgetPolicy.parseCostInput("2.50")!!, 1e-9)
        assertEquals(1_000.0, BudgetPolicy.parseCostInput("1,000")!!, 1e-9)
    }

    @Test
    fun `parseCostInput rejects malformed input`() {
        assertNull(BudgetPolicy.parseCostInput("1.2.3"))
        assertNull(BudgetPolicy.parseCostInput("."))
        assertNull(BudgetPolicy.parseCostInput("-1"))
        assertNull(BudgetPolicy.parseCostInput("2 元"))
        assertNull(BudgetPolicy.parseCostInput("99999"))
    }
}
