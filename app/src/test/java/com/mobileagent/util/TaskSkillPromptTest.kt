package com.mobileagent.util

import com.mobileagent.model.SkillConfig
import org.junit.Assert.assertEquals
import org.junit.Test

class TaskSkillPromptTest {

    private fun skill(
        id: String,
        name: String = "技能$id",
        content: String = "正文",
        enabled: Boolean = true
    ) = SkillConfig(id = id, name = name, content = content, enabled = enabled)

    @Test
    fun `no skillId returns payload unchanged`() {
        assertEquals("办事", TaskSkillPrompt.build("办事", null, listOf(skill("s1"))))
        assertEquals("办事", TaskSkillPrompt.build("办事", "", listOf(skill("s1"))))
        assertEquals("办事", TaskSkillPrompt.build("办事", "  ", listOf(skill("s1"))))
    }

    @Test
    fun `unknown skillId returns payload unchanged`() {
        assertEquals("办事", TaskSkillPrompt.build("办事", "missing", listOf(skill("s1"))))
    }

    @Test
    fun `disabled skill is not injected`() {
        assertEquals(
            "办事",
            TaskSkillPrompt.build("办事", "s1", listOf(skill("s1", enabled = false)))
        )
    }

    @Test
    fun `enabled skill is prefixed with its body`() {
        val out = TaskSkillPrompt.build("办事", "s1", listOf(skill("s1", name = "翻译")))
        // 前缀 + 空行 + 原 payload，顺序不能反
        assertEquals("[Skill: 翻译]\n正文\n\n办事", out)
    }

    @Test
    fun `blank body falls back to payload`() {
        assertEquals("办事", TaskSkillPrompt.build("办事", "s1", listOf(skill("s1", content = "  \n "))))
    }

    @Test
    fun `blank name falls back to id`() {
        val out = TaskSkillPrompt.build("办事", "s1", listOf(skill("s1", name = "", content = "正文")))
        assertEquals("[Skill: s1]\n正文\n\n办事", out)
    }

    @Test
    fun `first matching skill wins when duplicated ids`() {
        val out = TaskSkillPrompt.build(
            "办事",
            "s1",
            listOf(skill("s1", name = "甲", content = "甲文"), skill("s1", name = "乙", content = "乙文"))
        )
        assertEquals("[Skill: 甲]\n甲文\n\n办事", out)
    }
}
