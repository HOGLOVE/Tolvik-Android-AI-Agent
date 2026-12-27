package com.mobileagent.data.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [formatMcpResult] 的单测：原来 HTTP / stdio 各有一份重复实现，合并后在这里统一守。 */
class McpResultFormatTest {

    private fun obj(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject

    @Test
    fun `纯 text 段按换行拼接且不是错误`() {
        val result = formatMcpResult(
            obj("""{"content":[{"type":"text","text":"a"},{"type":"text","text":"b"}]}""")
        )
        assertEquals("a\nb", result.text)
        assertFalse(result.isError)
    }

    @Test
    fun `isError 为真时标记为错误`() {
        val result = formatMcpResult(
            obj("""{"isError":true,"content":[{"type":"text","text":"boom"}]}""")
        )
        assertEquals("boom", result.text)
        assertTrue(result.isError)
    }

    @Test
    fun `非 text 段原样序列化而不是丢弃`() {
        val result = formatMcpResult(
            obj("""{"content":[{"type":"image","data":"xx"}]}""")
        )
        assertTrue(result.text.contains("\"data\""))
        assertTrue(result.text.contains("xx"))
    }

    @Test
    fun `内容为空时退回整个 result 的 JSON`() {
        val result = formatMcpResult(obj("""{"content":[]}"""))
        assertTrue(result.text.contains("content"))
        assertFalse(result.isError)
    }

    @Test
    fun `超长正文按 maxChars 截断`() {
        val long = "x".repeat(50)
        val result = formatMcpResult(
            obj("""{"content":[{"type":"text","text":"$long"}]}"""),
            maxChars = 10
        )
        assertEquals(10, result.text.length)
    }

    @Test
    fun `content 缺失时不抛异常`() {
        val result = formatMcpResult(obj("{}"))
        assertFalse(result.isError)
        assertTrue(result.text.isNotBlank())
    }
}
