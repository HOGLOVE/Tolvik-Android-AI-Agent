package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 分发层角色文件解析（1.23.105）：`agents/<name>.md` 的 YAML frontmatter + 正文。
 */
class ParseAgentMarkdownTest {

    private val full = """
        ---
        name: 代码审阅
        description: 只读审阅，不改文件
        model: inherit
        tools:
          - file_reader
          - grep
        ---
        你是一名严格的代码审阅者。
        只指出问题，不改文件。
    """.trimIndent()

    @Test
    fun parsesFullFields() {
        val role = parseAgentMarkdown(full)

        assertEquals("代码审阅", role?.name)
        // id 取 name：id 是必填项，frontmatter 里只有 name 可当标识
        assertEquals("代码审阅", role?.id)
        assertEquals("只读审阅，不改文件", role?.description)
        // 正文赋给 systemPromptSuffix，且不含 frontmatter
        assertEquals("你是一名严格的代码审阅者。\n只指出问题，不改文件。", role?.systemPromptSuffix)
        // 来源固定为分发层，originId 由调用方填
        assertEquals(RoleOrigin.DISTRIBUTED, role?.origin)
        assertNull(role?.originId)
    }

    @Test
    fun parsesToolsList() {
        val role = parseAgentMarkdown(full)

        assertEquals(listOf("file_reader", "grep"), role?.tools)
    }

    @Test
    fun inheritModelMapsToEmptyString() {
        // model: inherit 是「跟随父级」的写法，落到数据模型上必须是空串
        // （applySubAgentRole 用空串表示跟随）
        assertEquals("", parseAgentMarkdown(full)?.model)
    }

    @Test
    fun explicitModelIsKept() {
        val role = parseAgentMarkdown(
            """
            ---
            name: fast
            model: deepseek@deepseek-chat
            ---
            快速执行。
            """.trimIndent()
        )

        assertEquals("deepseek@deepseek-chat", role?.model)
    }

    @Test
    fun missingNameReturnsNull() {
        val role = parseAgentMarkdown(
            """
            ---
            description: 没有名字
            tools:
              - grep
            ---
            正文
            """.trimIndent()
        )

        assertNull(role)
    }

    @Test
    fun blankNameReturnsNull() {
        val role = parseAgentMarkdown(
            """
            ---
            name:
            description: 名字是空的
            ---
            正文
            """.trimIndent()
        )

        assertNull(role)
    }

    @Test
    fun noFrontmatterReturnsNull() {
        // 与 parseSkillMarkdown 的差异：技能缺 frontmatter 会退化成一个可用技能，
        // 角色不行——没有 name 就没法做 id，返回 null 让调用方跳过并提示。
        assertNull(parseAgentMarkdown("你是一名审阅者。\n只指出问题，不改文件。"))
    }

    @Test
    fun unclosedFrontmatterReturnsNull() {
        assertNull(
            parseAgentMarkdown(
                """
                ---
                name: review
                description: 没闭合
                正文
                """.trimIndent()
            )
        )
    }

    @Test
    fun emptyInputReturnsNull() {
        assertNull(parseAgentMarkdown(""))
        assertNull(parseAgentMarkdown("   \n\n"))
    }

    @Test
    fun crlfAndBomAreTolerated() {
        val raw = "\uFEFF---\r\nname: review\r\ndescription: 审阅\r\n---\r\n正文\r\n"
        val role = parseAgentMarkdown(raw)

        assertEquals("review", role?.id)
        assertEquals("审阅", role?.description)
        assertEquals("正文", role?.systemPromptSuffix)
    }

    @Test
    fun quotesAroundValuesAreStripped() {
        val role = parseAgentMarkdown(
            """
            ---
            name: "review"
            description: '只读审阅'
            tools: ["grep", "file_reader"]
            ---
            正文
            """.trimIndent()
        )

        assertEquals("review", role?.name)
        assertEquals("只读审阅", role?.description)
        // 行内 YAML 列表也要能解析
        assertEquals(listOf("grep", "file_reader"), role?.tools)
    }

    @Test
    fun noToolsYieldsEmptyList() {
        val role = parseAgentMarkdown(
            """
            ---
            name: plain
            ---
            正文
            """.trimIndent()
        )

        // 空集语义 = 跟随全局启用集，不是「没有工具」
        assertTrue(role?.tools?.isEmpty() == true)
    }

    @Test
    fun bodyDashLinesAreNotTakenAsTools() {
        val role = parseAgentMarkdown(
            """
            ---
            name: review
            description: 说明
            ---
            步骤如下：
            - 先读文件
            - 再给结论
            """.trimIndent()
        )

        // frontmatter 之外的 `- xxx` 不是工具项
        assertTrue(role?.tools?.isEmpty() == true)
        assertTrue(role?.systemPromptSuffix?.contains("先读文件") == true)
    }
}
