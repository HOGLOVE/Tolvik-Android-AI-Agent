package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TokenBudgetTest {

    @Test
    fun emptyTextIsZeroTokens() {
        assertEquals(0, TokenBudget.estimateTokens(""))
    }

    @Test
    fun asciiCountsThreePointThreeCharsPerToken() {
        // 1.23.111：ASCII 权重 6/20 = 0.3 token/字符，约 3.33 字符/token
        assertEquals(1, TokenBudget.estimateTokens("abc"))
        assertEquals(3, TokenBudget.estimateTokens("a".repeat(10)))
    }

    @Test
    fun cjkCountsTwoPointFiveCharsPerToken() {
        // 1.23.111：中日韩权重 8/20 = 0.4 token/字符，即 2.5 字符/token
        assertEquals(1, TokenBudget.estimateTokens("上下"))
        assertEquals(2, TokenBudget.estimateTokens("上下文"))
    }

    @Test
    fun mixedTextRoundsUp() {
        // 1 个汉字(权重 8) + 1 个 ASCII(权重 6) = 14 → 向上取整为 1
        assertEquals(1, TokenBudget.estimateTokens("中a"))
        // 2 个汉字(16) + 4 个 ASCII(24) = 40 → 2
        assertEquals(2, TokenBudget.estimateTokens("上下abcd"))
        // 阈值注释口径：40_000 中文字符 ≈ 16k tokens（2.5 字符/token）
        val cjk40k = TokenBudget.estimateTokens("上".repeat(40_000))
        assertTrue("40_000 汉字应落在 16k tokens 附近，实测 $cjk40k", cjk40k in 15_900..16_100)
    }

    @Test
    fun multiTextSumsUp() {
        // "上下"=1 token、"abc"=1 token、""=0
        assertEquals(2, TokenBudget.estimateTokens(listOf("上下", "abc", "")))
    }

    @Test
    fun unsetWindowFallsBackToDefaultChars() {
        assertEquals(
            ContextCompressor.DEFAULT_THRESHOLD_CHARS,
            TokenBudget.compressThresholdChars(
                windowTokens = TokenBudget.UNSET_WINDOW_TOKENS,
                keepRecentChars = 1_000,
                maxHistoryChars = 48_000
            )
        )
        assertEquals(0, TokenBudget.compressThresholdTokens(TokenBudget.UNSET_WINDOW_TOKENS))
    }

    @Test
    fun largeWindowIsClampedBelowHistoryBudget() {
        val threshold = TokenBudget.compressThresholdChars(
            windowTokens = 128_000,
            keepRecentChars = 1_000,
            maxHistoryChars = 48_000
        )

        assertEquals(47_999, threshold)
        assertTrue("派生阈值必须小于裁剪预算，否则压缩永不触发", threshold < 48_000)
    }

    @Test
    fun smallWindowIsClampedAboveKeepRegion() {
        val threshold = TokenBudget.compressThresholdChars(
            windowTokens = 4_000,
            keepRecentChars = 20_000,
            maxHistoryChars = 48_000
        )

        assertEquals(20_001, threshold)
    }

    @Test
    fun configuredWindowDerivesHalfOfWindow() {
        // 32_000 token 窗口 × 0.5 × 2.5 字符/token = 40_000 → 不钳（< 47_999）
        assertEquals(
            40_000,
            TokenBudget.compressThresholdChars(32_000, keepRecentChars = 0, maxHistoryChars = 48_000)
        )
        // 20_000 token 窗口 × 0.5 × 2.5 = 25_000，落在区间内不钳
        assertEquals(
            25_000,
            TokenBudget.compressThresholdChars(20_000, keepRecentChars = 1_000, maxHistoryChars = 48_000)
        )
    }

    @Test
    fun keepRegionLargerThanBudgetFallsBack() {
        val threshold = TokenBudget.compressThresholdChars(
            windowTokens = 128_000,
            keepRecentChars = 60_000,
            maxHistoryChars = 48_000
        )

        assertTrue("退化场景也必须给出一个小于裁剪预算的正阈值，实测 $threshold", threshold in 1..47_999)
    }

    @Test
    fun tokenThresholdIsHalfWindow() {
        assertEquals(64_000, TokenBudget.compressThresholdTokens(128_000))
        assertEquals(0, TokenBudget.compressThresholdTokens(-1))
    }

    @Test
    fun parseWindowTokensAcceptsDigitsAndSeparators() {
        assertEquals(128_000, TokenBudget.parseWindowTokensInput("128000"))
        assertEquals(128_000, TokenBudget.parseWindowTokensInput(" 128_000 "))
        assertEquals(128_000, TokenBudget.parseWindowTokensInput("128,000"))
        assertEquals(0, TokenBudget.parseWindowTokensInput(""))
        assertEquals(0, TokenBudget.parseWindowTokensInput("   "))
        assertEquals(0, TokenBudget.parseWindowTokensInput("0"))
    }

    @Test
    fun parseWindowTokensRejectsInvalidOrTooLarge() {
        assertNull(TokenBudget.parseWindowTokensInput("12a3"))
        assertNull(TokenBudget.parseWindowTokensInput("-1"))
        assertNull(TokenBudget.parseWindowTokensInput("1.5"))
        assertNull(TokenBudget.parseWindowTokensInput("2000001"))
        assertEquals(TokenBudget.MAX_WINDOW_TOKENS, TokenBudget.parseWindowTokensInput("2000000"))
    }

    @Test
    fun parsedWindowDrivesThreshold() {
        val window = TokenBudget.parseWindowTokensInput("128_000")!!
        assertEquals(64_000, TokenBudget.compressThresholdTokens(window))
        assertEquals(
            47_999,
            TokenBudget.compressThresholdChars(window, keepRecentChars = 1_000, maxHistoryChars = 48_000)
        )
    }}
