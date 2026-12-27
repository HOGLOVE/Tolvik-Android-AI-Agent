package com.mobileagent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 技能列表的排序 / 搜索（1.23.96）。 */
class SkillQueryTest {

    private fun skill(name: String, description: String = "") =
        SkillConfig(id = name, name = name, description = description)

    @Test
    fun `empty query returns original list unchanged`() {
        val list = listOf(skill("b"), skill("a"))
        assertEquals(list, filterSkills(list, ""))
        assertEquals(list, filterSkills(list, "   "))
    }

    @Test
    fun `filters by name ignoring case`() {
        val list = listOf(skill("Weather"), skill("Backlog"), skill("i18n-audit"))
        val hit = filterSkills(list, "WEATHER")
        assertEquals(listOf("Weather"), hit.map { it.name })
    }

    @Test
    fun `filters by description too`() {
        // 用户常常只记得「那个查回收站的技能」，描述参与匹配才找得到
        val list = listOf(
            skill("recycle-find", "回收站取证"),
            skill("backlog", "待办核对")
        )
        assertEquals(listOf("recycle-find"), filterSkills(list, "回收站").map { it.name })
    }

    @Test
    fun `no match returns empty list`() {
        val list = listOf(skill("a"), skill("b"))
        assertTrue(filterSkills(list, "zzz").isEmpty())
    }

    @Test
    fun `import order keeps original sequence`() {
        val list = listOf(skill("c"), skill("a"), skill("b"))
        assertEquals(listOf("c", "a", "b"), sortSkills(list, SkillSortOrder.IMPORTED).map { it.name })
    }

    @Test
    fun `name order sorts case-insensitively`() {
        val list = listOf(skill("beta"), skill("Alpha"), skill("gamma"))
        assertEquals(
            listOf("Alpha", "beta", "gamma"),
            sortSkills(list, SkillSortOrder.NAME).map { it.name }
        )
    }

    @Test
    fun `query combines filter and sort`() {
        val list = listOf(
            skill("zeta", "查询天气"),
            skill("alpha", "查询天气"),
            skill("beta", "别的")
        )
        val result = querySkills(list, "天气", SkillSortOrder.NAME)
        assertEquals(listOf("alpha", "zeta"), result.map { it.name })
    }

    @Test
    fun `sort is stable for equal names`() {
        // 同名（理论上不该有，但历史数据可能有）时不得打乱相对顺序，否则列表每次重组都跳
        val a = SkillConfig(id = "1", name = "same")
        val b = SkillConfig(id = "2", name = "same")
        assertEquals(listOf("1", "2"), sortSkills(listOf(a, b), SkillSortOrder.NAME).map { it.id })
    }
}
