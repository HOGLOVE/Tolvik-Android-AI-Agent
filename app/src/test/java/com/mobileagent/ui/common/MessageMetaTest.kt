package com.mobileagent.ui.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageMetaTest {

    @Test
    fun showsTokensSpeedAndDuration() {
        val line = messageMetaLine(
            promptTokens = 298,
            completionTokens = 65,
            durationMs = 1100,
            firstTokenMs = 100
        )

        assertEquals("↑298 tokens ↓65 tokens  ⚡65.0 tok/s  ⏱1.1s", line)
    }

    @Test
    fun omitsSpeedWhenNoUsage() {
        val line = messageMetaLine(null, null, 900, null)

        assertEquals("⏱0.9s", line)
    }

    @Test
    fun appendsInjectedMemoryCount() {
        val line = messageMetaLine(
            298, 65, 1100, 100,
            memoryLabel = "记忆 3"
        )

        assertEquals("↑298 tokens ↓65 tokens  ⚡65.0 tok/s  ⏱1.1s  记忆 3", line)
    }

    @Test
    fun showsMemoryCountAloneWhenNoOtherMeta() {
        assertEquals("记忆 2", messageMetaLine(null, null, null, null, memoryLabel = "记忆 2"))
    }

    @Test
    fun blankMemoryLabelIsIgnored() {
        assertNull(messageMetaLine(null, null, null, null, memoryLabel = "  "))
    }

    @Test
    fun returnsNullWhenNothingToShow() {
        assertNull(messageMetaLine(null, null, null, null))
    }

    @Test
    fun computesSpeedFromGenerationWindow() {
        // 100 token / (2000-1000 ms) = 100 tok/s
        assertEquals(100f, generationSpeed(100, 2000, 1000)!!, 0.01f)
        assertNull(generationSpeed(0, 2000, 1000))
        assertNull(generationSpeed(10, null, null))
    }

    @Test
    fun formatsReasoningLabel() {
        assertEquals("0.3", reasoningSecondsText(300))
        assertEquals("12", reasoningSecondsText(12_300))
    }

    @Test
    fun returnsNullForMissingOrUntimedReasoning() {
        // 无耗时：不显示「思考了 0.0 秒」这种假数据。
        assertNull(reasoningSecondsText(null))
        assertNull(reasoningSecondsText(0))
        // 小于 100ms 会被格式化成 0.0，同样视为无效。
        assertNull(reasoningSecondsText(99))
        assertEquals("0.1", reasoningSecondsText(100))
        // 负值（异常数据）也要兜住。
        assertNull(reasoningSecondsText(-5))
    }

    @Test
    fun keepsTokensWhenUsagePresent() {
        val line = messageMetaLine(10, 0, null, null)
        assertTrue(line!!.contains("↑10 tokens ↓0 tokens"))
    }

    @Test
    fun compactsLargeTokenCounts() {
        val line = messageMetaLine(2600, 127, 8100, 100)

        // 127 token / 8.0s = 15.9 tok/s
        assertEquals("↑2.6k tokens ↓127 tokens  ⚡15.9 tok/s  ⏱8.1s", line)
    }

    @Test
    fun compactsVeryLargeTokenCounts() {
        assertEquals("690.1M", compactTokenCount(690_100_000))
        assertEquals("12.3k", compactTokenCount(12_300))
        assertEquals("1.0k", compactTokenCount(1_000))
        assertEquals("456", compactTokenCount(456))
    }

    @Test
    fun showsCachedTokensBesideInput() {
        val line = messageMetaLine(2600, 127, 8100, 100, cachedTokens = 2300, cachedLabel = "缓存")

        assertEquals("↑2.6k tokens（缓存 2.3k） ↓127 tokens  ⚡15.9 tok/s  ⏱8.1s", line)
    }

    @Test
    fun hidesCachedTokensWhenZeroOrUnknown() {
        val withLabel = messageMetaLine(100, 50, null, null, cachedTokens = 0, cachedLabel = "缓存")
        assertFalse(withLabel!!.contains("缓存"))

        val withoutLabel = messageMetaLine(100, 50, null, null, cachedTokens = 40, cachedLabel = null)
        assertFalse(withoutLabel!!.contains("缓存"))

        val blankLabel = messageMetaLine(100, 50, null, null, cachedTokens = 40, cachedLabel = "  ")
        assertFalse(blankLabel!!.contains("缓存"))
    }

    @Test
    fun cachedTokensCanExceedInputWithoutBreakingLayout() {
        // 供应商偶尔会把缓存 token 报得比 prompt 还大；只作展示，不能反转为负数或截断
        val line = messageMetaLine(10, 5, null, null, cachedTokens = 999, cachedLabel = "缓存")

        assertEquals("↑10 tokens（缓存 999） ↓5 tokens", line)
    }
}
