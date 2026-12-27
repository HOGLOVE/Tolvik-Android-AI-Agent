package com.mobileagent.agent

import com.mobileagent.model.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TeamPolicyTest {

    // ---------- 并发容量 ----------

    @Test
    fun concurrencyCapsAtFour() {
        assertEquals(4, TeamPolicy.concurrency(8))
        assertEquals(4, TeamPolicy.concurrency(4))
        assertEquals(2, TeamPolicy.concurrency(2))
    }

    @Test
    fun concurrencyTreatsZeroAsCapNotUnlimited() {
        // 0 = 不限 是子代理的语义，但团队必须封顶：否则 6 个成员会同时打满供应商 429
        // 0 与负数都按「未设置」处理，统一封顶到 MAX_TEAM_CONCURRENCY
        assertEquals(TeamPolicy.MAX_TEAM_CONCURRENCY, TeamPolicy.concurrency(0))
        assertEquals(TeamPolicy.MAX_TEAM_CONCURRENCY, TeamPolicy.concurrency(-1))
    }

    @Test
    fun clampMembersBoundsToOneToSix() {
        assertEquals(1, TeamPolicy.clampMembers(0))
        assertEquals(1, TeamPolicy.clampMembers(-3))
        assertEquals(6, TeamPolicy.clampMembers(6))
        assertEquals(6, TeamPolicy.clampMembers(99))
    }

    // ---------- 预算 ----------

    @Test
    fun budgetZeroMeansUnlimited() {
        assertNull(TeamPolicy.effectiveBudget(0, 128_000))
        assertNull(TeamPolicy.effectiveBudget(-1, 128_000))
    }

    @Test
    fun budgetIsNotCappedByWindowBecauseItIsCumulativeAccounting() {
        // 1.23.39：团队预算是累计记账上限，不是单次请求大小，不再按窗口 60% 封顶。
        // 旧行为把 120k 悄悄砍成 76.8k，4 个成员的固定开销就吃满，全部连一轮都跑不动。
        assertEquals(120_000, TeamPolicy.effectiveBudget(120_000, 128_000))
        assertEquals(120_000, TeamPolicy.effectiveBudget(120_000, 4_000))
    }

    @Test
    fun budgetKeepsRequestedWhenBelowCap() {
        assertEquals(20_000, TeamPolicy.effectiveBudget(20_000, 128_000))
    }

    @Test
    fun budgetUncappedWhenWindowUnknown() {
        assertEquals(120_000, TeamPolicy.effectiveBudget(120_000, null))
        assertEquals(120_000, TeamPolicy.effectiveBudget(120_000, 0))
    }

    @Test
    fun budgetNeverCollapsesBelowFloor() {
        // 32k 窗口 × 60% = 19.2k，正常；但极小窗口不许把预算压到几百
        assertTrue((TeamPolicy.effectiveBudget(120_000, 4_000) ?: 0) >= 8_000)
    }

    @Test
    fun strictestKnownWindowUsesSmallestPositiveValue() {
        assertEquals(32_000, TeamPolicy.strictestKnownWindowTokens(listOf(128_000, 32_000, 64_000)))
        assertEquals(32_000, TeamPolicy.strictestKnownWindowTokens(listOf(0, -1, 32_000)))
    }

    @Test
    fun strictestKnownWindowIsUnknownWhenAllCandidatesAreUnknown() {
        assertNull(TeamPolicy.strictestKnownWindowTokens(listOf(0, -1)))
        assertNull(TeamPolicy.strictestKnownWindowTokens(emptyList()))
    }

    @Test
    fun windowIsNotGuessedFromModelName() {
        assertEquals(0, TeamPolicy.modelWindowTokens("gemini-1.5-pro"))
        assertEquals(0, TeamPolicy.modelWindowTokens("claude-3-5-sonnet"))
        assertEquals(0, TeamPolicy.modelWindowTokens("deepseek-flash"))
        assertEquals(0, TeamPolicy.modelWindowTokens("some-unknown-model"))
        assertEquals(0, TeamPolicy.modelWindowTokens(""))
    }

    // ---------- 收尾阈值 ----------

    @Test
    fun wrapsUpAtEightyPercent() {
        assertFalse(TeamPolicy.shouldWrapUp(79_999, 100_000, alreadyInjected = false))
        assertTrue(TeamPolicy.shouldWrapUp(80_000, 100_000, alreadyInjected = false))
    }

    @Test
    fun wrapUpInjectedOnlyOnce() {
        // 第二轮再判断时必须返回 false：否则每轮都往历史里塞一条「立即收尾」
        assertFalse(TeamPolicy.shouldWrapUp(90_000, 100_000, alreadyInjected = true))
    }

    @Test
    fun wrapUpNeverFiresWithoutBudget() {
        assertFalse(TeamPolicy.shouldWrapUp(10_000_000, null, alreadyInjected = false))
        assertFalse(TeamPolicy.shouldWrapUp(10_000_000, 0, alreadyInjected = false))
    }

    // ---------- 摘要拼装 ----------

    @Test
    fun digestHasOneLinePerMember() {
        val digest = TeamDigest.build(
            "三件事都查完了",
            listOf(
                TeamMemberResult("检索", "找到两个可疑文件。细节略。", steps = 3),
                TeamMemberResult("复核", "结论一致", steps = 1)
            )
        )

        assertTrue(digest.contains("三件事都查完了"))
        assertTrue(digest.contains("- 检索 · 找到两个可疑文件 · 步数 3"))
        assertTrue(digest.contains("- 复核 · 结论一致 · 步数 1"))
        // 只保留首句：第二句不能进摘要
        assertFalse(digest.contains("细节略"))
    }

    @Test
    fun digestMarksFailedMemberWithReason() {
        val digest = TeamDigest.build(
            null,
            listOf(
                TeamMemberResult("检索", "", steps = 0, failed = true, reason = "上游 500"),
                TeamMemberResult("复核", "", steps = 0, failed = true)
            )
        )

        assertTrue(digest.contains("失败：上游 500"))
        assertTrue("没给原因时只说失败", digest.contains("· 失败 · 步数 0"))
    }

    @Test
    fun digestMarksBudgetSkippedMemberWithoutFailure() {
        val digest = TeamDigest.build(
            null,
            listOf(
                TeamMemberResult("检索", "结论A", steps = 2),
                TeamMemberResult("复核", "", steps = 0, budgetSkipped = true, reason = "预算耗尽，未完成")
            )
        )

        assertTrue(digest.contains("预算不足·未执行"))
        assertFalse(digest.contains("失败："))
        assertTrue(digest.contains("结论A"))
    }

    @Test
    fun digestHandlesEmptyMembers() {
        assertEquals("(团队没有成员)", TeamDigest.build(null, emptyList()))
        assertEquals("标题", TeamDigest.build("标题", emptyList()))
    }

    @Test
    fun oneLineTruncatesLongConclusion() {
        val long = "这是一段很长的结论".repeat(20)
        val line = TeamDigest.oneLine(TeamMemberResult("r", long, steps = 1))

        assertTrue("应截断到 60 字以内，实际 ${line.length}", line.length <= TeamDigest.MEMBER_LINE_CHARS)
        assertTrue(line.endsWith("…"))
    }

    @Test
    fun oneLineHandlesEmptyConclusion() {
        assertEquals("无结论（0 步）", TeamDigest.oneLine(TeamMemberResult("r", null, steps = 0)))
        assertEquals("无结论（0 步）", TeamDigest.oneLine(TeamMemberResult("r", "   ", steps = 0)))
        assertEquals("无结论", TeamDigest.oneLine(TeamMemberResult("r", null, steps = 3)))
    }

    // ---------- 角色套用 ----------

    private val base = AppSettings(
        model = "global-model",
        subAgentModel = "sub-model",
        enabledTools = setOf("read_file", "write_file", "spawn_agent")
    )

    @Test
    fun nullRoleKeepsBehaviorButStripsSpawnAgent() {
        val applied = applySubAgentRole(base, null)

        assertEquals(base.model, applied.model)
        assertEquals(base.systemPrompt, applied.systemPrompt)
        assertFalse("spawn_agent" in applied.enabledTools)
        assertTrue("read_file" in applied.enabledTools)
    }

    @Test
    fun roleOverridesModelAndAppendsPrompt() {
        val role = SubAgentRole(
            id = "audit",
            systemPromptSuffix = "你只做只读审计，不要改文件。",
            model = "audit-model"
        )
        val applied = applySubAgentRole(base, role)

        assertEquals("audit-model", applied.model)
        assertTrue(applied.systemPrompt.endsWith("你只做只读审计，不要改文件。"))
    }

    @Test
    fun roleToolsIntersectWithGlobalEnabled() {
        val role = SubAgentRole(id = "audit", tools = listOf("read_file", "device"))
        val applied = applySubAgentRole(base, role)

        // device 未在全局启用 → 不能因为角色写了就放开（最小可用原则）
        assertEquals(setOf("read_file"), applied.enabledTools)
    }

    @Test
    fun roleCannotReenableSpawnAgent() {
        val role = SubAgentRole(id = "audit", tools = listOf("spawn_agent", "read_file"))
        val applied = applySubAgentRole(base, role)

        assertFalse("防套娃必须始终生效", "spawn_agent" in applied.enabledTools)
    }

    @Test
    fun emptyRoleToolsFollowsGlobal() {
        val role = SubAgentRole(id = "plain")
        val applied = applySubAgentRole(base, role)

        assertEquals(setOf("read_file", "write_file"), applied.enabledTools)
    }

    @Test
    fun roleModelBlankFallsBackToSubAgentModel() {
        val role = SubAgentRole(id = "plain", model = "")
        val applied = applySubAgentRole(base.copy(model = "sub-model"), role)

        assertEquals("sub-model", applied.model)
    }

    @Test
    fun byIdOrNullFindsAndMisses() {
        val roles = listOf(SubAgentRole(id = "a"), SubAgentRole(id = "b"))

        assertEquals("b", roles.byIdOrNull("b")?.id)
        assertNull(roles.byIdOrNull("c"))
        assertNull(roles.byIdOrNull(null))
        assertNull(roles.byIdOrNull(" "))
    }
}
