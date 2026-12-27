package com.mobileagent.model

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * `toolSetDelta`：把工具集的整体写回改写成原子增删的差集计算。
 *
 * 背景（backlog #4）：旧写法在 `applyGlobal` 里 `setEnabledTools(after)` 整份覆盖，
 * 并发时会把另一处刚启用的工具写丢。
 */
class ToolSetDeltaTest {

    @Test
    fun `新增项进 added，移除项进 removed`() {
        val (added, removed) = toolSetDelta(setOf("a", "b"), setOf("b", "c"))
        assertEquals(setOf("c"), added)
        assertEquals(setOf("a"), removed)
    }

    @Test
    fun `无变化时两侧都为空`() {
        val (added, removed) = toolSetDelta(setOf("a", "b"), setOf("a", "b"))
        assertEquals(emptySet<String>(), added)
        assertEquals(emptySet<String>(), removed)
    }

    @Test
    fun `从空到有全算新增`() {
        val (added, removed) = toolSetDelta(emptySet(), setOf("x", "y"))
        assertEquals(setOf("x", "y"), added)
        assertEquals(emptySet<String>(), removed)
    }

    @Test
    fun `从有到空全算移除`() {
        val (added, removed) = toolSetDelta(setOf("x"), emptySet())
        assertEquals(emptySet<String>(), added)
        assertEquals(setOf("x"), removed)
    }

    @Test
    fun `并发新增的工具不在任何一侧，因此不会被覆盖掉`() {
        // 用户改的是 a→a+local；并发协程此刻加了 mcp_1。
        // 差集只在 a / local 之间算，mcp_1 既不加也不减，写入后仍然保留。
        val userBefore = setOf("a")
        val userAfter = setOf("a", "local")
        val (added, removed) = toolSetDelta(userBefore, userAfter)
        val storeNow = setOf("a", "mcp_1") // 并发协程刚写入
        val afterApply = (storeNow + added) - removed
        assertEquals(setOf("a", "local", "mcp_1"), afterApply)
    }
}
