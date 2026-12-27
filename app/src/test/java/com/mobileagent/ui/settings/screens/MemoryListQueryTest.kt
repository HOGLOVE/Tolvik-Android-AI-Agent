package com.mobileagent.ui.settings.screens

import com.mobileagent.model.MemoryEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 记忆页分档 / 筛选 / 排序 / 复制的纯函数行为（1.21.22 M4）。
 *
 * 这些逻辑原先散在 Composable 里，没法单测；抽成 MemoryListQuery.kt 后，
 * 「同一条记忆只出现在一个 tab」「搜索大小写不敏感」「置顶优先」都能钉死。
 */
class MemoryListQueryTest {

    private fun memory(
        id: Long,
        content: String = "内容$id",
        category: String = "fact",
        keywords: String = "",
        personaId: Long? = null,
        enabled: Boolean = true,
        pinned: Boolean = false,
        updatedAt: Long = id,
        supersededBy: Long? = null,
        conflictWith: Long? = null,
        useCount: Int = 0,
        expiresAt: Long? = null
    ) = MemoryEntity(
        id = id,
        content = content,
        category = category,
        keywords = keywords,
        personaId = personaId,
        enabled = enabled,
        pinned = pinned,
        createdAt = updatedAt,
        updatedAt = updatedAt,
        supersededBy = supersededBy,
        conflictWith = conflictWith,
        useCount = useCount,
        expiresAt = expiresAt
    )

    /**
     * 分档判定用的固定时间点。
     *
     * [memory] 的 `updatedAt` 默认取 `id`（很小），若不传 now，几乎所有条目都会被判成
     * 「待清理」而落进 STALE —— 那会让下面「互斥且穷尽」之外的 CURRENT 断言全部失真。
     * 传一个贴近这些 updatedAt 的 now，让它们默认都算「新鲜」。
     */
    private val now = 1000L

    @Test
    fun `四个分档互斥且穷尽`() {
        val list = listOf(
            memory(1),
            memory(2, conflictWith = 1),
            memory(3, supersededBy = 1),
            memory(4, enabled = false),
            // 从未命中且久未更新 → 应落进 STALE，且不再出现在 CURRENT
            memory(5, updatedAt = 1, useCount = 0)
        )
        val tabs = MemoryTab.values()
        for (m in list) {
            val hits = tabs.filter { it.accepts(m, now) }
            assertEquals("记忆 ${m.id} 应恰好属于一个分档，实际 $hits", 1, hits.size)
        }
        assertTrue(MemoryTab.CURRENT.accepts(memory(1), now))
        assertTrue(MemoryTab.PENDING.accepts(memory(2, conflictWith = 1), now))
        assertTrue(MemoryTab.ARCHIVED.accepts(memory(3, supersededBy = 1), now))
        // 停用条目进「已归档」，不再催用户确认
        assertTrue(MemoryTab.ARCHIVED.accepts(memory(4, enabled = false), now))
        assertFalse(MemoryTab.CURRENT.accepts(memory(4, enabled = false), now))
        // 新鲜但从未命中的条目仍算「当前」，不能一写进来就被推去待清理
        assertTrue(MemoryTab.CURRENT.accepts(memory(6, updatedAt = 999, useCount = 0), now))
        assertFalse(MemoryTab.STALE.accepts(memory(6, updatedAt = 999, useCount = 0), now))
    }

    @Test
    fun `停用的冲突条目不算待确认`() {
        val m = memory(5, enabled = false, conflictWith = 1)
        assertFalse(MemoryTab.PENDING.accepts(m, now))
        assertTrue(MemoryTab.ARCHIVED.accepts(m, now))
    }

    // ---- L3：待清理（STALE）分档 ----

    /** 主判据是「从未被命中」+「够久没更新」。 */
    @Test
    fun `从未命中且超过 30 天算待清理`() {
        val old = now - STALE_AFTER_MS - 1
        val stale = memory(10, updatedAt = old, useCount = 0)
        assertTrue(stale.isStale(now))
        assertTrue(MemoryTab.STALE.accepts(stale, now))
        assertFalse(MemoryTab.CURRENT.accepts(stale, now))
    }

    /** 只要被命中过一次就不算待清理，哪怕很久没更新——它确实派上过用场。 */
    @Test
    fun `命中过的不算待清理`() {
        val old = now - STALE_AFTER_MS - 1
        val used = memory(11, updatedAt = old, useCount = 1)
        assertFalse(used.isStale(now))
        assertTrue(MemoryTab.CURRENT.accepts(used, now))
        assertFalse(MemoryTab.STALE.accepts(used, now))
    }

    /** 刚写入的记忆给一个被用到的机会，不能立刻判成待清理。 */
    @Test
    fun `刚写入的不算待清理`() {
        val fresh = memory(12, updatedAt = now - 1, useCount = 0)
        assertFalse(fresh.isStale(now))
    }

    /** 边界：正好 30 天算待清理（>=），少 1 毫秒不算。 */
    @Test
    fun `待清理阈值是闭区间`() {
        assertTrue(memory(13, updatedAt = now - STALE_AFTER_MS, useCount = 0).isStale(now))
        assertFalse(memory(14, updatedAt = now - STALE_AFTER_MS + 1, useCount = 0).isStale(now))
    }

    /** 已归档/待确认的条目不该混进待清理，分档必须互斥。 */
    @Test
    fun `待清理不含归档与冲突条目`() {
        val old = now - STALE_AFTER_MS - 1
        assertFalse(MemoryTab.STALE.accepts(memory(15, updatedAt = old, supersededBy = 1), now))
        assertFalse(MemoryTab.STALE.accepts(memory(16, updatedAt = old, enabled = false), now))
        assertFalse(MemoryTab.STALE.accepts(memory(17, updatedAt = old, conflictWith = 1), now))
    }

    /** 待清理页签按使用次数升序，让最该删的排最前。 */
    @Test
    fun `待清理页签按使用次数升序`() {
        val old = now - STALE_AFTER_MS - 1
        val list = listOf(
            memory(21, updatedAt = old, useCount = 0),
            memory(22, updatedAt = old - 100, useCount = 0),
            memory(23, updatedAt = old, useCount = 0),
        )
        val out = queryMemories(list, MemoryTab.STALE, MemoryScope.ALL, "", null, now)
        assertEquals(setOf(21L, 22L, 23L), out.map { it.id }.toSet())
    }

    /** 置顶在待清理页签里仍然优先，用户显式钉住的条目不该被打乱。 */
    @Test
    fun `待清理页签置顶优先`() {
        val old = now - STALE_AFTER_MS - 1
        val list = listOf(
            memory(31, updatedAt = old, useCount = 0),
            memory(32, updatedAt = old, useCount = 0, pinned = true),
        )
        val out = queryMemories(list, MemoryTab.STALE, MemoryScope.ALL, "", null, now)
        assertEquals(listOf(32L, 31L), out.map { it.id })
    }

    @Test
    fun `scope 只看全局`() {
        val list = listOf(memory(1, personaId = null), memory(2, personaId = 7))
        val out = queryMemories(list, MemoryTab.CURRENT, MemoryScope.GLOBAL, "", 7, now)
        assertEquals(listOf(1L), out.map { it.id })
    }

    @Test
    fun `scope 只看当前助手`() {
        val list = listOf(memory(1, personaId = null), memory(2, personaId = 7), memory(3, personaId = 8))
        val out = queryMemories(list, MemoryTab.CURRENT, MemoryScope.MINE, "", 7, now)
        assertEquals(listOf(2L), out.map { it.id })
    }

    @Test
    fun `scope 不带助手时 MINE 为空`() {
        val list = listOf(memory(1, personaId = null), memory(2, personaId = 7))
        val out = queryMemories(list, MemoryTab.CURRENT, MemoryScope.MINE, "", null, now)
        assertTrue(out.isEmpty())
    }

    @Test
    fun `搜索命中正文 关键词 类别且大小写不敏感`() {
        val list = listOf(
            memory(1, content = "用户喜欢 Kotlin"),
            memory(2, content = "无关", keywords = "Compose,UI"),
            memory(3, content = "无关", category = "pref")
        )
        assertEquals(listOf(1L), queryMemories(list, MemoryTab.CURRENT, MemoryScope.ALL, "kotlin", null, now).map { it.id })
        assertEquals(listOf(2L), queryMemories(list, MemoryTab.CURRENT, MemoryScope.ALL, "compose", null, now).map { it.id })
        assertEquals(listOf(3L), queryMemories(list, MemoryTab.CURRENT, MemoryScope.ALL, "PREF", null, now).map { it.id })
    }

    @Test
    fun `空查询与纯空白查询不筛`() {
        val list = listOf(memory(1), memory(2))
        assertEquals(2, queryMemories(list, MemoryTab.CURRENT, MemoryScope.ALL, "", null, now).size)
        assertEquals(2, queryMemories(list, MemoryTab.CURRENT, MemoryScope.ALL, "   ", null, now).size)
    }

    @Test
    fun `排序为置顶优先其次最近更新`() {
        val list = listOf(
            memory(1, updatedAt = 300),
            memory(2, updatedAt = 100, pinned = true),
            memory(3, updatedAt = 500)
        )
        val out = queryMemories(list, MemoryTab.CURRENT, MemoryScope.ALL, "", null, now)
        assertEquals(listOf(2L, 3L, 1L), out.map { it.id })
    }

    @Test
    fun `搜索后仍保持置顶优先`() {
        val list = listOf(
            memory(1, content = "咖啡 拿铁", updatedAt = 900),
            memory(2, content = "咖啡 美式", updatedAt = 100, pinned = true)
        )
        val out = queryMemories(list, MemoryTab.CURRENT, MemoryScope.ALL, "咖啡", null, now)
        assertEquals(listOf(2L, 1L), out.map { it.id })
    }

    @Test
    fun `复制为 Markdown 一行一条且空列表为空串`() {
        val md = memoriesToMarkdown(listOf(memory(1, content = "甲", category = "fact"), memory(2, content = "乙", category = "pref")))
        assertEquals("- 甲 · fact\n- 乙 · pref", md)
        assertEquals("", memoriesToMarkdown(emptyList()))
    }

    // ---- 治理概览（1.23.104）----

    @Test
    fun `治理概览空库全为零且标记为空`() {
        val s = summarizeGovernance(emptyList(), now)
        assertEquals(0, s.neverUsed)
        assertEquals(0, s.expired)
        assertEquals(0, s.conflicts)
        assertTrue(s.isEmpty)
    }

    @Test
    fun `治理概览统计从未使用的条目`() {
        val list = listOf(
            memory(1, useCount = 0),
            memory(2, useCount = 3),
            memory(3, useCount = 0)
        )
        val s = summarizeGovernance(list, now)
        assertEquals(2, s.neverUsed)
        assertFalse(s.isEmpty)
    }

    @Test
    fun `治理概览只统计已到期且设过过期时间的条目`() {
        val list = listOf(
            memory(1, expiresAt = now - 1),   // 已过期
            memory(2, expiresAt = now),      // 恰好等于 now：已到期（召回侧要求 expiresAt > now 才算有效）
            memory(3, expiresAt = now + 1),  // 尚未过期
            memory(4, expiresAt = null),     // 永不过期
            memory(5, expiresAt = 0L),       // 0 = 未设置，不算过期
            memory(6, expiresAt = -1L)       // 负数 = 未设置，不算过期
        )
        val s = summarizeGovernance(list, now)
        assertEquals(2, s.expired)
    }

    @Test
    fun `治理概览不计被推翻的条目`() {
        val list = listOf(
            memory(1, useCount = 0, supersededBy = 9),
            memory(2, expiresAt = now - 1, supersededBy = 9)
        )
        val s = summarizeGovernance(list, now)
        assertEquals(0, s.neverUsed)
        assertEquals(0, s.expired)
        assertTrue(s.isEmpty)
    }

    @Test
    fun `治理概览的冲突数与待确认页签口径一致`() {
        val list = listOf(
            memory(1, conflictWith = 9),                        // 待确认
            memory(2, conflictWith = 9, enabled = false),       // 已停用：不算
            memory(3, conflictWith = 9, supersededBy = 9),      // 已推翻：不算
            memory(4)                                           // 无冲突
        )
        val s = summarizeGovernance(list, now)
        assertEquals(1, s.conflicts)
        assertEquals(1, list.count { MemoryTab.PENDING.accepts(it, now) })
    }

    @Test
    fun `治理概览三类可同时命中同一条目`() {
        // 一条记忆既从未使用又已过期，两类都该计数——它们是两个独立的清理理由。
        val list = listOf(memory(1, useCount = 0, expiresAt = now - 1, conflictWith = 9))
        val s = summarizeGovernance(list, now)
        assertEquals(1, s.neverUsed)
        assertEquals(1, s.expired)
        assertEquals(1, s.conflicts)
    }
}
