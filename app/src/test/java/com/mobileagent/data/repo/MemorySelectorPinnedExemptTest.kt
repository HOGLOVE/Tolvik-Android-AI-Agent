package com.mobileagent.data.repo

import com.mobileagent.model.MemoryEntity
import com.mobileagent.model.MEMORY_OTHER
import com.mobileagent.model.MEMORY_PREF
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MemorySelectorPinnedExemptTest {

    private fun mem(
        id: Long,
        content: String,
        pinned: Boolean = false,
        category: String = MEMORY_OTHER,
        confidence: Int = 100
    ) = MemoryEntity(
        id = id, content = content, category = category, pinned = pinned,
        enabled = true, personaId = null, createdAt = 0, updatedAt = 0,
        confidence = confidence
    )

    @Test
    fun `pinned long memory exempt from budget as first overflow item`() {
        val short = mem(1, "短记忆A", category = MEMORY_PREF)
        val pinnedLong = mem(2, "工作流约束".repeat(120), pinned = true) // ~480 字符（超预算 200）
        val shortB = mem(3, "短记忆B")
        val picked = MemorySelector.select(
            listOf(short, pinnedLong, shortB),
            "短记忆A 工作流约束 短记忆B",
            MemoryRecallConfig(budgetChars = 200, topK = 8, perCategoryQuota = 8)
        )
        // pinned 长记忆应被注入（豁免），且后续短条目仍能按预算继续装入
        assertTrue(picked.any { it.id == 2L })
    }

    @Test
    fun `non-pinned long memory still budget capped`() {
        val short = mem(1, "短记忆A", category = MEMORY_PREF)
        val long = mem(2, "普通长记忆".repeat(120))
        val picked = MemorySelector.select(
            listOf(short, long),
            "短记忆A 普通长记忆",
            MemoryRecallConfig(budgetChars = 200, topK = 8, perCategoryQuota = 8)
        )
        // 非 pinned 长条目放不下就停（第一条保底规则不适用于已有一条时）
        assertEquals(listOf(1L), picked.map { it.id })
    }

    @Test
    fun `pinned exemption capped at 2000 chars`() {
        val huge = mem(1, "超长".repeat(1500), pinned = true) // 3000 字符 > 2000 上限
        val picked = MemorySelector.select(
            listOf(huge, mem(2, "短记忆")),
            "超长 短记忆",
            MemoryRecallConfig(budgetChars = 200, topK = 8, perCategoryQuota = 8)
        )
        // 超过豁免上限：仍然保第一条（至少保留 1 条的旧规则）
        assertEquals(listOf(1L), picked.map { it.id })
    }

    @Test
    fun `second pinned item does not get exemption`() {
        val pinnedA = mem(1, "pinned-甲".repeat(60), pinned = true)
        val pinnedB = mem(2, "pinned-乙".repeat(60), pinned = true)
        val picked = MemorySelector.select(
            listOf(pinnedA, pinnedB),
            "pinned-甲 pinned-乙",
            MemoryRecallConfig(budgetChars = 200, topK = 8, perCategoryQuota = 8)
        )
        assertTrue(picked.any { it.id == 1L })
        assertTrue(picked.none { it.id == 2L })
    }
}
