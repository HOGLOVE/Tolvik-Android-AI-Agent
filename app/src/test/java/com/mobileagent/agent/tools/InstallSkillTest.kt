package com.mobileagent.agent.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class InstallSkillTest {

    @Test
    fun `parses frontmatter name and description`() {
        val raw = """
            ---
            name: 天气助手
            description: 查询天气
            ---
            正文内容
        """.trimIndent()
        val skill = buildSkillFrom(raw)
        assertEquals("天气助手", skill.name)
        assertEquals("查询天气", skill.description)
        assertTrue(skill.content.contains("正文内容"))
    }

    @Test
    fun `falls back to first line when no frontmatter`() {
        val skill = buildSkillFrom("我的技能\n第二行")
        assertEquals("我的技能", skill.name)
        assertTrue(skill.content.contains("第二行"))
    }

    @Test
    fun `generates distinct ids`() {
        assertNotEquals(buildSkillFrom("x").id, buildSkillFrom("x").id)
    }
}