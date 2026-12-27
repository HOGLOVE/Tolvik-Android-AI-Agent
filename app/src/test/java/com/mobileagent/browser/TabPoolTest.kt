package com.mobileagent.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 多标签回收策略的纯 JVM 单测（1.21.28，P4）。 */
class TabPoolTest {

    @Test
    fun keepsAllWhenUnderLimit() {
        val slots = listOf(
            TabSlot(id = 1, lastUsedAt = 10, active = true),
            TabSlot(id = 2, lastUsedAt = 20, active = false),
            TabSlot(id = 3, lastUsedAt = 30, active = false),
        )
        assertNull(TabPool.pickEviction(slots, limit = 5))
    }

    @Test
    fun evictsLeastRecentlyUsedInactiveTab() {
        val slots = listOf(
            TabSlot(id = 1, lastUsedAt = 900, active = true),
            TabSlot(id = 2, lastUsedAt = 100, active = false),
            TabSlot(id = 3, lastUsedAt = 500, active = false),
        )
        assertEquals(2, TabPool.pickEviction(slots, limit = 3))
    }

    @Test
    fun neverEvictsActiveTab() {
        val slots = listOf(
            TabSlot(id = 7, lastUsedAt = 1, active = true),
            TabSlot(id = 8, lastUsedAt = 900, active = false),
            TabSlot(id = 9, lastUsedAt = 800, active = false),
        )
        // 即便 active 的最久未用，也只能淘汰其它标签里最久的那一个
        assertEquals(9, TabPool.pickEviction(slots, limit = 3))
    }

    @Test
    fun returnsNullWhenEverythingIsActive() {
        val slots = listOf(
            TabSlot(id = 1, lastUsedAt = 10, active = true),
            TabSlot(id = 2, lastUsedAt = 20, active = true),
        )
        assertNull(TabPool.pickEviction(slots, limit = 2))
    }

    @Test
    fun neverEvictsTheOnlyTab() {
        listOf(
            listOf(TabSlot(id = 1, lastUsedAt = 10, active = false)),
            listOf(TabSlot(id = 1, lastUsedAt = 10, active = true)),
        ).forEach { slots ->
            assertNull(TabPool.pickEviction(slots, limit = 1))
            assertNull(TabPool.pickEviction(slots, limit = 5))
        }
    }

    @Test
    fun tiesBreakOnSmallerId() {
        val slots = listOf(
            TabSlot(id = 4, lastUsedAt = 77, active = true),
            TabSlot(id = 2, lastUsedAt = 50, active = false),
            TabSlot(id = 3, lastUsedAt = 50, active = false),
        )
        assertEquals(2, TabPool.pickEviction(slots, limit = 3))
    }

    @Test
    fun emptyPoolHasNothingToEvict() {
        assertNull(TabPool.pickEviction(emptyList(), limit = 5))
    }

    @Test
    fun defaultLimitIsFiveTabs() {
        val slots = (1..TabPool.MAX_TABS).map { TabSlot(id = it, lastUsedAt = it.toLong(), active = false) }
        assertEquals(1, TabPool.pickEviction(slots))
    }
}
