package com.mobileagent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `paths:` frontmatter 解析（1.23.107）。
 *
 * 这些用例锁的是「技能声明怎么写才生效」——路径规则一旦解析错，
 * 表现为「技能装了但规则从不触发」，且运行期没有任何报错，只能靠单测兜住。
 */
class SkillPathsTest {

    @Test
    fun `行内逗号分隔`() {
        val raw = "---\nname: x\npaths: src/**/*.kt, migrations/**\n---\nbody"
        assertEquals(listOf("src/**/*.kt", "migrations/**"), parseSkillPaths(raw))
    }

    @Test
    fun `块状列表`() {
        val raw = """
            ---
            name: x
            paths:
              - src/**/*.kt
              - migrations/**
            ---
            body
        """.trimIndent()
        assertEquals(listOf("src/**/*.kt", "migrations/**"), parseSkillPaths(raw))
    }

    @Test
    fun `块状列表结束后能继续解析其它键`() {
        // paths 块后面还有别的 key 时，不能把后续行误当列表项吞掉
        val raw = """
            ---
            paths:
              - a/**
            description: 描述
            ---
            body
        """.trimIndent()
        assertEquals(listOf("a/**"), parseSkillPaths(raw))
    }

    @Test
    fun `方括号包裹的写法`() {
        val raw = "---\npaths: [a/**, b/**]\n---\nbody"
        assertEquals(listOf("a/**", "b/**"), parseSkillPaths(raw))
    }

    @Test
    fun `去掉值两端的引号`() {
        val raw = "---\npaths: \"src/**/*.ts\", 'lib/**'\n---\nbody"
        assertEquals(listOf("src/**/*.ts", "lib/**"), parseSkillPaths(raw))
    }

    @Test
    fun `没有 frontmatter 时返回空列表`() {
        assertTrue(parseSkillPaths("# 技能\n正文").isEmpty())
    }

    @Test
    fun `frontmatter 未闭合时返回空列表`() {
        assertTrue(parseSkillPaths("---\npaths: a/**\n没有闭合").isEmpty())
    }

    @Test
    fun `没有 paths 键时返回空列表`() {
        val raw = "---\nname: x\ndescription: y\n---\nbody"
        assertTrue(parseSkillPaths(raw).isEmpty())
    }

    @Test
    fun `paths 为空值时返回空列表`() {
        assertTrue(parseSkillPaths("---\npaths:\n---\nbody").isEmpty())
    }

    @Test
    fun `空项被丢弃`() {
        val raw = "---\npaths: a/**, , b/**\n---\nbody"
        assertEquals(listOf("a/**", "b/**"), parseSkillPaths(raw))
    }

    @Test
    fun `重复项去重且保持首次出现顺序`() {
        val raw = "---\npaths: b/**, a/**, b/**\n---\nbody"
        assertEquals(listOf("b/**", "a/**"), parseSkillPaths(raw))
    }

    @Test
    fun `键名大小写不敏感`() {
        val raw = "---\nPaths: src/**\n---\nbody"
        assertEquals(listOf("src/**"), parseSkillPaths(raw))
    }

    @Test
    fun `CRLF 换行也能解析`() {
        val raw = "---\r\npaths: src/**\r\n---\r\nbody"
        assertEquals(listOf("src/**"), parseSkillPaths(raw))
    }

    @Test
    fun `空串返回空列表`() {
        assertTrue(parseSkillPaths("").isEmpty())
    }
}
