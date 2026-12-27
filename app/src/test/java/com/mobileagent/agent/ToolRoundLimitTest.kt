package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 轮次上限判定：0（或负数）= 不限制。 */
class ToolRoundLimitTest {

    @Test
    fun `zero or negative max never reaches the limit`() {
        listOf(0, -1, -100).forEach { max ->
            listOf(1, 8, 50, Int.MAX_VALUE).forEach { round ->
                assertFalse("max=$max round=$round", isRoundLimitReached(round, max))
            }
        }
    }

    @Test
    fun `positive max stops exactly at the limit`() {
        assertFalse(isRoundLimitReached(1, 4))
        assertFalse(isRoundLimitReached(3, 4))
        assertTrue(isRoundLimitReached(4, 4))
        assertTrue(isRoundLimitReached(5, 4))
    }

    @Test
    fun `max of one stops after the first round`() {
        assertTrue(isRoundLimitReached(1, 1))
    }

    @Test
    fun `loop upper bound is unbounded only for non positive max`() {
        assertEquals(Int.MAX_VALUE, roundLoopUpperBound(0))
        assertEquals(Int.MAX_VALUE, roundLoopUpperBound(-3))
        assertEquals(1, roundLoopUpperBound(1))
        assertEquals(50, roundLoopUpperBound(50))
    }
}
