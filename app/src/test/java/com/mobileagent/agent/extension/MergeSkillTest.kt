package com.mobileagent.agent.extension

import com.mobileagent.model.SkillConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** install_skill / 界面导入同名技能时按名字覆盖（而不是不断追加同名条目）。 */
class MergeSkillTest {

    private fun skill(id: String, name: String, content: String = "", enabled: Boolean = true) =
        SkillConfig(id = id, name = name, content = content, enabled = enabled)

    @Test
    fun `同名条目被原位替换并复用旧 id`() {
        val list = listOf(skill("a", "甲", "旧"), skill("b", "乙", "乙正文"))
        val out = mergeSkillInto(list, skill("new", "甲", "新"))

        assertEquals(2, out.size)
        assertEquals("a", out[0].id)
        assertEquals("新", out[0].content)
        assertEquals("乙", out[1].name)
    }

    @Test
    fun `同名的多余重复条目被清掉`() {
        val list = listOf(
            skill("a", "甲", "旧"),
            skill("b", "乙", "乙正文"),
            skill("c", "甲", "中间版本"),
            skill("d", "甲", "又一个")
        )
        val out = mergeSkillInto(list, skill("new", "甲", "新"))

        assertEquals(listOf("甲", "乙"), out.map { it.name })
        assertEquals(2, out.size)
        assertEquals("a", out[0].id)
        assertEquals("新", out[0].content)
    }

    @Test
    fun `重装不改动用户的停用状态`() {
        val list = listOf(skill("a", "甲", "旧", enabled = false))
        val out = mergeSkillInto(list, skill("new", "甲", "新", enabled = true))

        assertEquals(1, out.size)
        assertEquals("a", out[0].id)
        assertTrue(!out[0].enabled)
    }

    @Test
    fun `没有同名时追加到末尾`() {
        val list = listOf(skill("a", "甲"))
        val out = mergeSkillInto(list, skill("new", "丙", "丙正文"))

        assertEquals(listOf("甲", "丙"), out.map { it.name })
        assertEquals("new", out[1].id)
    }

    @Test
    fun `空表时直接放入`() {
        val out = mergeSkillInto(emptyList(), skill("new", "甲", "正文"))
        assertEquals(1, out.size)
        assertEquals("new", out[0].id)
    }
}

/**
 * 编辑保存时的重名判定。
 *
 * 与 [mergeSkillInto]（导入路径，按名覆盖）语义相反：编辑改名撞上已有条目时
 * 必须拒绝而不是覆盖——用户改的是这一条的正文，静默合并会删掉另一条。
 */
class SkillNameConflictTest {

    private fun skill(id: String, name: String) = SkillConfig(id = id, name = name)

    @Test
    fun `撞上其他条目的名字时返回该名字`() {
        val list = listOf(skill("a", "甲"), skill("b", "乙"))
        assertEquals("乙", findNameConflict(list, skill("a", "乙")))
    }

    @Test
    fun `名字没变时不算冲突`() {
        val list = listOf(skill("a", "甲"), skill("b", "乙"))
        assertEquals(null, findNameConflict(list, skill("a", "甲")))
    }

    @Test
    fun `改成全新名字不算冲突`() {
        val list = listOf(skill("a", "甲"))
        assertEquals(null, findNameConflict(list, skill("a", "丙")))
    }

    @Test
    fun `首尾空格不影响判定`() {
        val list = listOf(skill("a", "甲"), skill("b", "乙"))
        assertEquals("乙", findNameConflict(list, skill("a", " 乙 ")))
    }

    @Test
    fun `空名单不冲突`() {
        assertEquals(null, findNameConflict(emptyList(), skill("a", "甲")))
    }

    /** 空名不该被当成「与另一个空名冲突」——新建技能允许暂时留空。 */
    @Test
    fun `空名不参与判定`() {
        val list = listOf(skill("a", ""), skill("b", "乙"))
        assertEquals(null, findNameConflict(list, skill("c", "")))
    }
}
