package com.mobileagent.model

import org.junit.Assert.assertEquals
import org.junit.Test

class SkillMarkdownTest {

    @Test
    fun parsesFrontmatterNameAndDescription() {
        val raw = """
            ---
            name: 代码审查
            description: 审查 Kotlin 代码风格
            ---
            正文第一步
            正文第二步
        """.trimIndent()

        val (name, description, content) = parseSkillMarkdown(raw)

        assertEquals("代码审查", name)
        assertEquals("审查 Kotlin 代码风格", description)
        assertEquals("正文第一步\n正文第二步", content)
    }

    @Test
    fun stripsQuotesAroundValues() {
        val raw = "---\nname: \"Quoted\"\ndescription: '单引号'\n---\nbody"
        val (name, description, _) = parseSkillMarkdown(raw)
        assertEquals("Quoted", name)
        assertEquals("单引号", description)
    }

    @Test
    fun fallsBackWhenNoFrontmatter() {
        val raw = "# 我的技能\n\n一些正文"
        val (name, description, content) = parseSkillMarkdown(raw)
        assertEquals("# 我的技能", name)
        assertEquals("", description)
        assertEquals(raw, content)
    }

    @Test
    fun unclosedFrontmatterFallsBack() {
        val raw = "---\nname: x\n没有闭合"
        val (_, _, content) = parseSkillMarkdown(raw)
        assertEquals(raw.trim(), content)
    }
}
