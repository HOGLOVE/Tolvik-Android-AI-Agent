package com.mobileagent.ui.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownTableTest {

    private fun tables(markdown: String): List<Block.Table> =
        parseBlocks(markdown).filterIsInstance<Block.Table>()

    @Test
    fun `parses simple table`() {
        val markdown = """
            | Name | Age |
            | --- | --- |
            | Alice | 30 |
            | Bob | 25 |
        """.trimIndent()

        val rows = tables(markdown).single().rows
        assertEquals(3, rows.size)
        assertEquals(listOf("Name", "Age"), rows[0])
        assertEquals(listOf("Alice", "30"), rows[1])
        assertEquals(listOf("Bob", "25"), rows[2])
    }

    @Test
    fun `separator row is not treated as data`() {
        val markdown = """
            | A | B |
            | :-- | --: |
            | 1 | 2 |
        """.trimIndent()

        val rows = tables(markdown).single().rows
        assertEquals(2, rows.size)
        assertEquals(listOf("A", "B"), rows[0])
        assertEquals(listOf("1", "2"), rows[1])
    }

    @Test
    fun `plain pipe text without separator is not a table`() {
        assertTrue(tables("a | b | c").isEmpty())
    }

    @Test
    fun `code block longer than threshold is detected`() {
        val code = (1..30).joinToString("\n") { "line $it" }
        val markdown = "```\n$code\n```"

        val block = parseBlocks(markdown).filterIsInstance<Block.Code>().single()
        assertTrue(block.content.lines().size > COLLAPSE_LINE_THRESHOLD)
    }

    @Test
    fun `code block keeps language tag`() {
        val markdown = "```kotlin\nval x = 1\n```"
        val block = parseBlocks(markdown).filterIsInstance<Block.Code>().single()
        assertEquals("kotlin", block.language)
        assertEquals("val x = 1", block.content)
    }
}
