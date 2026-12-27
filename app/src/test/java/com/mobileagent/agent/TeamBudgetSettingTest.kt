package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import com.mobileagent.model.AppSettings
import org.junit.Test

/**
 * 团队预算人工可调（1.21.23）的纯函数口径。
 *
 * 设置值与模型值合成后必须仍受 [TeamPolicy.MIN_BUDGET_TOKENS] 约束：
 * 用户能在设置页选 0（不限）与 30k 起，但模型自己传 200 时不能被当成「团队只剩 200 token」。
 */
class TeamBudgetSettingTest {

    @Test
    fun configuredZeroIgnoresModelBudget() {
        // 全局「不限」是硬上限：真不限，忽略调用方传入的 budget_tokens（大值/小值都不采信）
        assertEquals(0, TeamPolicy.resolveBudget(0, 60_000))
        assertEquals(0, TeamPolicy.resolveBudget(0, 200))
        assertEquals(0, TeamPolicy.resolveBudget(0, 0))
    }

    @Test
    fun configuredValueWinsWhenModelSilent() {
        assertEquals(30_000, TeamPolicy.resolveBudget(30_000, 0))
    }

    @Test
    fun smallerOfTheTwoWins() {
        // 设置当上限用：模型要 500k 不能顶掉用户设的 30k
        assertEquals(30_000, TeamPolicy.resolveBudget(30_000, 500_000))
        // 模型要得比设置少也照模型来，省的是用户的钱
        assertEquals(40_000, TeamPolicy.resolveBudget(120_000, 40_000))
    }

    @Test
    fun resolvedBudgetLiftedToFloor() {
        // 下限只对有限预算生效；全局不限（configured<=0）不被抬升，返回 0
        assertEquals(TeamPolicy.MIN_BUDGET_TOKENS, TeamPolicy.resolveBudget(1, 0))
        assertEquals(0, TeamPolicy.resolveBudget(0, 200))
        assertEquals(0, TeamPolicy.resolveBudget(0, 0))
    }

    @Test
    fun teamWindowIncludesSubAgentAndFallbackModelsAcrossRoles() {
        val settings = AppSettings(
            model = "main-model",
            subAgentModel = "sub-agent-model",
            fallbackModel = "fallback-model"
        )
        val roles = listOf(SubAgentRole(id = "research", model = "role-model"))
        val members = listOf(
            TeamMemberSpec(role = null, task = "ordinary"),
            TeamMemberSpec(role = "research", task = "research")
        )
        val windows = mapOf(
            "sub-agent-model" to 128_000,
            "fallback-model" to 32_000,
            "role-model" to 64_000
        )

        val resolved = resolveTeamModelWindowTokens(settings, members, roles) { candidate ->
            windows[candidate.model] ?: 0
        }

        // 普通成员的 fallback 32k 比子代理主模型 128k 小；角色成员的主模型 64k 也纳入同一预算。
        assertEquals(32_000, resolved)
    }

    @Test
    fun teamWindowIgnoresUnknownRoleAndDoesNotGuessUnknownModels() {
        val settings = AppSettings(model = "main-model", subAgentModel = "unknown-sub")
        val members = listOf(TeamMemberSpec(role = "missing", task = "ignored"))
        val resolved = resolveTeamModelWindowTokens(settings, members, emptyList()) { 0 }
        assertNull(resolved)
    }

    @Test
    fun effectiveBudgetLiftsSmallRequest() {
        // 原实现只给「窗口封顶结果」加下限，模型传 200 就真按 200 算，第一轮即触发 80%
        assertEquals(TeamPolicy.MIN_BUDGET_TOKENS, TeamPolicy.effectiveBudget(200, null))
        assertNull(TeamPolicy.effectiveBudget(0, 128_000))
    }
}
