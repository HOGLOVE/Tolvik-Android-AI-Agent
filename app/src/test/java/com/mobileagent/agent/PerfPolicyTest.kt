package com.mobileagent.agent

import com.mobileagent.model.PerfMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PerfPolicyTest {

    // ---- 工具并发上限 ----

    @Test
    fun fastKeepsHistoricalParallelism() {
        assertEquals(4, PerfPolicy.toolConcurrencyFor(PerfMode.FAST))
        assertEquals(PerfPolicy.MAX_PARALLEL_TOOLS, PerfPolicy.toolConcurrencyFor(PerfMode.FAST))
    }

    @Test
    fun gentleAndSlowLowerParallelism() {
        // 名义上限：GENTLE 2 / SLOW 1。实现上 GENTLE/SLOW 都不起真并发（见 canParallelTools），
        // 这个值只作为文档与 subAgentLimitFor 的取值来源。
        assertEquals(2, PerfPolicy.toolConcurrencyFor(PerfMode.GENTLE))
        assertEquals(1, PerfPolicy.toolConcurrencyFor(PerfMode.SLOW))
    }

    @Test
    fun onlyFastTakesParallelBranch() {
        assertTrue(PerfPolicy.canParallelTools(PerfMode.FAST))
        // GENTLE/SLOW 一律落到串行分支：复用现成逻辑，不新写并发语义
        assertFalse(PerfPolicy.canParallelTools(PerfMode.GENTLE))
        assertFalse(PerfPolicy.canParallelTools(PerfMode.SLOW))
    }
    // ---- 子代理并发收窄 ----

    @Test
    fun fastDoesNotNarrowSubAgentLimit() {
        assertNull(PerfPolicy.subAgentLimitFor(PerfMode.FAST))
    }

    @Test
    fun effectiveLimitTakesMinWithUserSetting() {
        // 用户设了 4，慢速档收到 1
        assertEquals(1, PerfPolicy.effectiveSubAgentLimit(PerfMode.SLOW, 4))
        assertEquals(2, PerfPolicy.effectiveSubAgentLimit(PerfMode.GENTLE, 4))
        // 用户设得比档位还严：以更严的为准
        assertEquals(1, PerfPolicy.effectiveSubAgentLimit(PerfMode.GENTLE, 1))
        // FAST 档原样返回用户设置
        assertEquals(4, PerfPolicy.effectiveSubAgentLimit(PerfMode.FAST, 4))
    }

    @Test
    fun effectiveLimitAppliesCapWhenUserSaysUnlimited() {
        // 用户上限 0 = 不限：慢速档的 cap 仍然要生效，否则慢速形同虚设
        assertEquals(2, PerfPolicy.effectiveSubAgentLimit(PerfMode.GENTLE, 0))
        assertEquals(1, PerfPolicy.effectiveSubAgentLimit(PerfMode.SLOW, 0))
    }

    // ---- 工具间停顿 ----

    @Test
    fun firstToolNeverWaits() {
        assertEquals(0L, PerfPolicy.toolGapMsFor(PerfMode.FAST, 0))
        assertEquals(0L, PerfPolicy.toolGapMsFor(PerfMode.GENTLE, 0))
        assertEquals(0L, PerfPolicy.toolGapMsFor(PerfMode.SLOW, 0))
    }

    @Test
    fun fastModeHasNoGapForLaterTools() {
        // FAST 档行为与历史完全一致：后续工具也不停
        assertEquals(0L, PerfPolicy.toolGapMsFor(PerfMode.FAST, 1))
        assertEquals(0L, PerfPolicy.toolGapMsFor(PerfMode.FAST, 5))
    }

    @Test
    fun gentleAndSlowGapsIncrease() {
        assertTrue(PerfPolicy.toolGapMsFor(PerfMode.GENTLE, 1) > 0)
        assertTrue(PerfPolicy.toolGapMsFor(PerfMode.SLOW, 1) > PerfPolicy.toolGapMsFor(PerfMode.GENTLE, 1))
    }

    // ---- 流式 Delta 节流 ----

    @Test
    fun fastDoesNotThrottleDeltas() {
        assertEquals(0L, PerfPolicy.deltaThrottleMsFor(PerfMode.FAST))
    }

    @Test
    fun slowThrottlesMoreThanGentle() {
        assertTrue(PerfPolicy.deltaThrottleMsFor(PerfMode.GENTLE) > 0)
        assertTrue(PerfPolicy.deltaThrottleMsFor(PerfMode.SLOW) > PerfPolicy.deltaThrottleMsFor(PerfMode.GENTLE))
    }
}
