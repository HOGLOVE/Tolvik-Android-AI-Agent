package com.mobileagent.ui.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownBlockCacheTest {

    @Test
    fun `incremental parsing matches full parsing`() {
        val full = """
            # 标题

            第一段文字

            - 项目一
            - 项目二

            | A | B |
            | --- | --- |
            | 1 | 2 |

            ```kotlin
            val a = 1

            val b = 2
            ```

            结尾段落
        """.trimIndent()

        val cache = MarkdownBlockCache()
        val expected = parseBlocks(full)
        // 按行逐步追加：任何中间态都必须与「一次性全量解析」等价。
        // scan 的首个元素是空串，不对应任何输入行，跳过。
        full.lines().scan("") { acc, line -> if (acc.isEmpty()) line else "$acc\n$line" }
            .drop(1)
            .forEach { partial ->
                assertEquals(
                    "partial=$partial",
                    parseBlocks(partial),
                    cache.blocks(partial)
                )
            }
        assertEquals(expected, cache.blocks(full))
    }

    @Test
    fun `stable prefix ignores blank lines inside code fence`() {
        val lines = listOf("text", "", "```", "inside", "", "still inside", "```", "tail")
        // 只有第 2 行（索引 1）是代码块之外的空行
        assertEquals(2, stablePrefixLength(lines))
    }

    @Test
    fun `stable prefix is zero when no blank line outside fence`() {
        assertEquals(0, stablePrefixLength(listOf("a", "b")))
        assertEquals(0, stablePrefixLength(listOf("```", "", "```")))
    }

    @Test
    fun `cache reuses prefix across growing text`() {
        val cache = MarkdownBlockCache()
        val first = cache.blocks("第一段\n\n第二段")
        assertTrue(first.size == 2)
        // 同样的稳定前缀（"第一段\n\n"）不应触发重解析
        val second = cache.blocks("第一段\n\n第二段更长")
        assertEquals(first.first(), second.first())
        assertEquals(2, second.size)
    }

    @Test
    fun `plain single paragraph still parses`() {
        val blocks = MarkdownBlockCache().blocks("只有一段")
        assertEquals(1, blocks.size)
        assertTrue(blocks.single() is Block.Paragraph)
    }
}
