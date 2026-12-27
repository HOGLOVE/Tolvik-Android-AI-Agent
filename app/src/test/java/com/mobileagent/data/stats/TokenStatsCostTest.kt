package com.mobileagent.data.stats

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TokenStatsCostTest {

    @Test
    fun returnsNullWhenBothPricesUnset() {
        assertNull(TokenStats.estimateCost(1_000_000, 500_000, 0.0, 0.0))
    }

    @Test
    fun onlyInputPriceChargesPromptTokens() {
        val cost = TokenStats.estimateCost(500_000, 1_000_000, 2.0, 0.0)

        assertEquals(1.0, cost!!, 1E-9)
    }

    @Test
    fun onlyOutputPriceChargesCompletionTokens() {
        val cost = TokenStats.estimateCost(1_000_000, 200_000, 0.0, 10.0)

        assertEquals(2.0, cost!!, 1E-9)
    }

    @Test
    fun combinesInputAndOutputPrices() {
        val cost = TokenStats.estimateCost(250_000, 100_000, 4.0, 10.0)

        assertEquals(2.0, cost!!, 1E-9)
    }

    @Test
    fun zeroTokensCostZeroWhenPricesConfigured() {
        val cost = TokenStats.estimateCost(0, 0, 3.0, 15.0)

        assertEquals(0.0, cost!!, 1E-9)
    }

    @Test
    fun largeUsageMatchesHandCalculation() {
        // 690.1M prompt tokens @ $3/M = $2070.30
        val cost = TokenStats.estimateCost(690_100_000, 0, 3.0, 15.0)

        assertEquals(2070.3, cost!!, 1E-9)
    }

    @Test
    fun formatCostUsesTwoDecimals() {
        assertEquals("\$14.60", TokenStats.formatCost(14.6))
        assertEquals("\$3.00", TokenStats.formatCost(3.0))
        assertEquals("\$0.00", TokenStats.formatCost(0.0))
    }

    @Test
    fun subMillionTokensAreProrated() {
        val cost = TokenStats.estimateCost(1_000, 500, 3.0, 15.0)

        assertEquals(0.003 + 0.0075, cost!!, 1E-12)
    }

    @Test
    fun hugeUsageAndPriceAreComputable() {
        val cost = TokenStats.estimateCost(1_000_000_000, 1_000_000_000, 1000.0, 2000.0)

        assertEquals(3_000_000.0, cost!!, 1E-6)
    }

    @Test
    fun largeTokenCountsKeepPrecision() {
        // 超过 Int 上限的用量按 Long 计算，不应截断/溢出
        val cost = TokenStats.estimateCost(Int.MAX_VALUE.toLong() * 4, 0, 1.0, 0.0)

        assertEquals(Int.MAX_VALUE.toDouble() * 4 / 1_000_000.0, cost!!, 1E-6)
    }
}
