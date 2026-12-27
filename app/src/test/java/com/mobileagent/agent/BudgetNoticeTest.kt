package com.mobileagent.agent

import com.mobileagent.data.stats.BudgetLimits
import com.mobileagent.data.stats.BudgetVerdict
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 预算提示文案（1.23.44）。
 *
 * 这类文案唯一的失败方式是「说得不对」——用户照着提示去改设置，改完仍被拦。
 * 因此断言不看整句话，只看**该出现与不该出现的数字**：
 * 没配的上限不能出现在文案里，配了的必须带上已用值和上限值。
 */
class BudgetNoticeTest {

    private fun notice(
        verdict: BudgetVerdict,
        usedToday: Long = 0,
        usedSession: Long = 0,
        limits: BudgetLimits,
        usedCost: Double = 0.0
    ) = budgetExceededNotice(verdict, usedToday, usedSession, limits, usedCost)

    @Test
    fun `日限命中只说 token`() {
        val text = notice(
            BudgetVerdict.DAILY_EXCEEDED,
            usedToday = 120_000,
            limits = BudgetLimits(dailyTokens = 100_000)
        )
        assertTrue(text.contains("120.0k"))
        assertTrue(text.contains("100.0k"))
        assertFalse("没配会话上限就不该提会话", text.contains("本会话"))
        assertFalse(text.contains("$"))
    }

    @Test
    fun `会话加费用同时命中不会拼出上限 0`() {
        // 回归点：旧实现按 verdict 查表，BOTH 一律拼「今日 Token + 本会话」，
        // 于是这条会输出「今日 Token 预算已用完（… / 上限 0）」——用户看到的是明显的错数。
        val text = notice(
            BudgetVerdict.BOTH_EXCEEDED,
            usedSession = 50_000,
            limits = BudgetLimits(sessionTokens = 40_000, dailyCostUsd = 1.0),
            usedCost = 1.5
        )
        assertTrue(text.contains("本会话"))
        assertTrue(text.contains("$1.50"))
        assertFalse("日 token 上限是 0，不该被写进文案", text.contains("今日 Token"))
        assertFalse("上限 0", text.contains("上限 0）"))
    }

    @Test
    fun `三档同时命中时三条都出现`() {
        val text = notice(
            BudgetVerdict.BOTH_EXCEEDED,
            usedToday = 200_000,
            usedSession = 90_000,
            limits = BudgetLimits(
                dailyTokens = 100_000,
                sessionTokens = 80_000,
                dailyCostUsd = 1.0
            ),
            usedCost = 2.0
        )
        assertTrue(text.contains("今日 Token"))
        assertTrue(text.contains("今日费用"))
        assertTrue(text.contains("本会话"))
    }

    @Test
    fun `只超会话时提示可以新开会话`() {
        val text = notice(
            BudgetVerdict.SESSION_EXCEEDED,
            usedSession = 90_000,
            limits = BudgetLimits(sessionTokens = 80_000)
        )
        assertTrue(text.contains("新开一个会话"))
        assertFalse("日限没超，不该让用户等到 0 点", text.contains("0 点重置"))
    }

    @Test
    fun `超日限时提示每日重置而不是新开会话`() {
        val text = notice(
            BudgetVerdict.DAILY_EXCEEDED,
            usedToday = 200_000,
            limits = BudgetLimits(dailyTokens = 100_000)
        )
        assertTrue(text.contains("0 点重置"))
        assertFalse("日限超了，新开会话也没用", text.contains("新开一个会话"))
    }

    @Test
    fun `OK 不出文案`() {
        assertTrue(notice(BudgetVerdict.OK, limits = BudgetLimits()).isEmpty())
    }

    @Test
    fun `未配上限时提示里不出现 0 元`() {
        // 只配了 token 日限、没配费用上限：费用上限 0 意味着不限，
        // 文案里出现「上限 $0.00」会让用户以为额度是 0。
        val text = notice(
            BudgetVerdict.DAILY_EXCEEDED,
            usedToday = 200_000,
            limits = BudgetLimits(dailyTokens = 100_000),
            usedCost = 3.0
        )
        assertFalse(text.contains("$0.00"))
        assertFalse(text.contains("今日费用"))
    }

    @Test
    fun `80 percent 提示只在配了对应上限时出现`() {
        val tokenWarn = budgetWarningNotice(
            usedToday = 85_000,
            dailyLimit = 100_000,
            usedCostUsd = 0.9,
            dailyCostLimitUsd = 0.0
        )
        assertTrue(tokenWarn.contains("85.0k"))
        assertFalse("没配费用上限不该提钱", tokenWarn.contains("$"))

        val costWarn = budgetWarningNotice(
            usedToday = 0,
            dailyLimit = 0,
            usedCostUsd = 0.9,
            dailyCostLimitUsd = 1.0
        )
        assertTrue(costWarn.contains("$0.90"))
        // 「设置 → 高级 → Token 预算」是入口名，不算提 token 用量；这里只卡用量那半句。
        assertFalse("没配 token 上限不该提 token 用量", costWarn.contains("今日 Token 用量"))

        assertTrue(
            "两个上限都没配时不该产出提示",
            budgetWarningNotice(0, 0, 0.0, 0.0).isEmpty()
        )
    }
}
