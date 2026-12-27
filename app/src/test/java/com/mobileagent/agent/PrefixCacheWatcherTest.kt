package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 前缀缓存观测（1.21.30 L0）用例。
 *
 * 判定口径：连续 [PREFIX_CACHE_BROKEN_ROUNDS] 轮「prompt 超过 1024 且 0 命中」才算破裂，
 * 且只在跨过阈值那一轮返回 true（同一段连续 0 命中不重复上报）。
 */
class PrefixCacheWatcherTest {

    @Test
    fun `小 prompt 零命中不算破裂`() {
        val watcher = PrefixCacheWatcher()
        // 1024 及以下不参与判断：小 prompt 常没到供应商建缓存的最小长度。
        assertFalse(watcher.observe(1024, 0))
        assertFalse(watcher.observe(512, 0))
        assertEquals(0, watcher.zeroHitStreak)
    }

    @Test
    fun `连续两轮大 prompt 零命中在第二轮判破裂`() {
        val watcher = PrefixCacheWatcher()
        assertFalse("第一轮只记账不上报", watcher.observe(5000, 0))
        assertEquals(1, watcher.zeroHitStreak)
        assertTrue("第二轮跨过阈值", watcher.observe(6000, 0))
        assertEquals(2, watcher.zeroHitStreak)
    }

    @Test
    fun `同一段连续零命中只上报一次`() {
        val watcher = PrefixCacheWatcher()
        watcher.observe(5000, 0)
        assertTrue(watcher.observe(6000, 0))
        assertFalse("第三轮起不重复刷日志", watcher.observe(7000, 0))
        assertEquals(3, watcher.zeroHitStreak)
    }

    @Test
    fun `中途命中会重置连续段`() {
        val watcher = PrefixCacheWatcher()
        watcher.observe(5000, 0)
        assertFalse(watcher.observe(6000, 3000))
        assertEquals(0, watcher.zeroHitStreak)
        assertFalse("重置后要重新攒满两轮", watcher.observe(7000, 0))
        assertTrue(watcher.observe(8000, 0))
    }

    @Test
    fun `命中率按本轮用量计算`() {
        val watcher = PrefixCacheWatcher()
        watcher.observe(8000, 2000)
        assertEquals(0.25f, watcher.lastCacheHitRate!!, 0.0001f)
        assertEquals(8000, watcher.lastPromptTokens)
        watcher.observe(0, 0)
        assertNull("没有 prompt 用量时命中率无意义", watcher.lastCacheHitRate)
    }

    @Test
    fun `小 prompt 轮会打断大 prompt 连续段`() {
        val watcher = PrefixCacheWatcher()
        watcher.observe(5000, 0)
        assertFalse("小 prompt 轮不构成破裂证据，保守重置", watcher.observe(300, 0))
        assertEquals(0, watcher.zeroHitStreak)
        assertFalse(watcher.observe(5000, 0))
        assertTrue(watcher.observe(5000, 0))
    }
    @Test
    fun `Anthropic 首轮 cacheCreationTokens 大于 0 不算前缀破裂`() {
        val watcher = PrefixCacheWatcher()
        assertFalse(watcher.observe(promptTokens = 5000, cachedTokens = 0, cacheCreationTokens = 4800))
        assertEquals(0, watcher.zeroHitStreak)
        assertFalse(watcher.observe(promptTokens = 6000, cachedTokens = 0, cacheCreationTokens = 5800))
        assertEquals(0, watcher.zeroHitStreak)
    }

    @Test
    fun `按会话隔离的破裂诊断不会互相覆盖`() {
        PrefixCacheWatcher.recordBreakDiagnostic(101L, "session-101-diag")
        PrefixCacheWatcher.recordBreakDiagnostic(202L, "session-202-diag")
        assertEquals("session-101-diag", PrefixCacheWatcher.breakDiagnosticFor(101L))
        assertEquals("session-202-diag", PrefixCacheWatcher.breakDiagnosticFor(202L))
    }

    @Test
    fun `命中未归零但大幅骤降会标记 lastSharpDrop`() {
        val watcher = PrefixCacheWatcher()
        assertFalse(watcher.observe(promptTokens = 10_000, cachedTokens = 9_000))
        assertFalse(watcher.lastSharpDrop)
        assertFalse("未归零不计入 zeroHitStreak", watcher.observe(promptTokens = 10_500, cachedTokens = 800))
        assertEquals(0, watcher.zeroHitStreak)
        assertTrue(watcher.lastSharpDrop)
        // Anthropic 建缓存轮不算骤降
        assertFalse(watcher.observe(promptTokens = 10_000, cachedTokens = 9_000))
        assertFalse(watcher.observe(promptTokens = 10_500, cachedTokens = 500, cacheCreationTokens = 9_500))
        assertFalse(watcher.lastSharpDrop)
        // 新工具输出稀释命中率但 cachedTokens 未下跌，不算骤降
        assertFalse(watcher.observe(promptTokens = 5_000, cachedTokens = 4_500))
        assertFalse(watcher.observe(promptTokens = 15_000, cachedTokens = 4_500))
        assertFalse(watcher.lastSharpDrop)
    }

    @Test
    fun `observeHashes 兼容三参并能检测 config 变化`() {
        val watcher = PrefixCacheWatcher()
        watcher.observeHashes(toolsHash = 1L, staticSystemHash = 2L, historyPrefixHash = 3L, configHash = 10L)
        watcher.observeHashes(toolsHash = 1L, staticSystemHash = 2L, historyPrefixHash = 3L, configHash = 20L)
        assertEquals(listOf("config"), watcher.lastChangedSegments)
        // 三参旧签名保持兼容，不误报 config
        watcher.observeHashes(toolsHash = 1L, staticSystemHash = 2L, historyPrefixHash = 4L)
        assertEquals(listOf("history"), watcher.lastChangedSegments)
    }
}
