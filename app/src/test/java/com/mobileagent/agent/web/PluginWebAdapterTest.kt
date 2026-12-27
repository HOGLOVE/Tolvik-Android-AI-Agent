package com.mobileagent.agent.web

import com.mobileagent.agent.AgentTool
import com.mobileagent.agent.pluginToolName
import com.mobileagent.model.InstalledPlugin
import com.mobileagent.model.PLUGIN_DECLARATIVE
import com.mobileagent.model.PluginManifest
import com.mobileagent.model.PluginWebSpec
import com.mobileagent.model.ToolResult
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.23.35 任务书 3.3：插件通过 manifest 声明联网能力，宿主用统一接口调用；
 * 旧插件（未声明 web）完全不参与。
 */
class PluginWebAdapterTest {

    private class FakeTool(
        override val name: String,
        private val answer: (JsonObject) -> ToolResult
    ) : AgentTool {
        override val description = "fake"
        var lastArgs: JsonObject? = null
        override fun properties(): JsonObject = buildJsonObject {}
        override suspend fun invoke(args: JsonObject): ToolResult {
            lastArgs = args
            return answer(args)
        }
    }

    private fun plugin(web: PluginWebSpec?): InstalledPlugin = InstalledPlugin(
        manifest = PluginManifest(
            id = "demo.web",
            name = "联网示例",
            kind = PLUGIN_DECLARATIVE,
            web = web
        ),
        enabled = true,
        trusted = true
    )

    private fun spec() = PluginWebSpec(
        supportsSearch = true,
        supportsReadUrl = true,
        supportsPagination = true,
        supportedContentTypes = listOf("text/html"),
        maxResultSize = 10_000,
        searchTool = "search",
        readUrlTool = "read"
    )

    @Test
    fun `插件声明被翻译成通用能力`() {
        val adapter = PluginWebAdapter.from(plugin(spec()), emptyList()).single()
        assertTrue(adapter.capabilities.supportsSearch)
        assertTrue(adapter.capabilities.supportsReadUrl)
        assertTrue(adapter.capabilities.supportsPagination)
        assertTrue(adapter.capabilities.supportsResultReference)
        assertEquals(setOf("text/html"), adapter.capabilities.supportedContentTypes)
        assertEquals(10_000, adapter.capabilities.maxResultSize)
    }

    @Test
    fun `未声明 web 的旧插件不产生适配器`() {
        assertTrue(PluginWebAdapter.from(plugin(null), emptyList()).isEmpty())
        assertTrue(PluginWebAdapter.from(plugin(PluginWebSpec()), emptyList()).isEmpty())
    }

    @Test
    fun `搜索解析插件 JSON 并保留来源 URL`() = runBlocking {
        val tool = FakeTool(pluginToolName("demo.web", "search")) {
            ToolResult.ok(
                """{"results":[{"title":"T1","url":"https://a.example/x","snippet":"S1",
                   "source":"a.example","published_at":"2026-11-01"}]}"""
            )
        }
        val adapters = PluginWebAdapter.from(plugin(spec()), listOf(tool))
        val adapter = adapters.single()
        val response = adapter.search("q", 5)
        assertEquals(1, response.items.size)
        assertEquals("https://a.example/x", response.items[0].url)
        assertEquals("T1", response.items[0].title)
        assertEquals("2026-11-01", response.items[0].publishedAt)
        assertEquals("联网示例", response.provider)
        assertEquals("q", tool.lastArgs!!["query"].toString().trim('"'))
    }

    @Test
    fun `插件搜索失败时返回明确异常`() = runBlocking {
        val tool = FakeTool(pluginToolName("demo.web", "search")) {
            ToolResult.error("配额用完")
        }
        val adapter = PluginWebAdapter.from(plugin(spec()), listOf(tool)).single()
        val error = assertThrows(WebAccessException::class.java) {
            runBlocking { adapter.search("q", 5) }
        }
        assertTrue(error.message!!.contains("配额用完"))
    }

    @Test
    fun `插件返回非法来源 URL 时全部丢弃而不是伪造`() {
        val tool = FakeTool(pluginToolName("demo.web", "search")) {
            ToolResult.ok("""{"results":[{"title":"bad","url":"http://127.0.0.1/x"}]}""")
        }
        val adapter = PluginWebAdapter.from(plugin(spec()), listOf(tool)).single()
        assertThrows(WebAccessException::class.java) {
            runBlocking { adapter.search("q", 5) }
        }
    }

    @Test
    fun `阅读解析 JSON 正文与标题`() = runBlocking {
        val tool = FakeTool(pluginToolName("demo.web", "read")) {
            ToolResult.ok("""{"title":"文章","url":"https://a.example/x","content":"正文内容","content_type":"text/html"}""")
        }
        val adapter = PluginWebAdapter.from(plugin(spec()), listOf(tool)).single()
        val page = adapter.readUrl("https://a.example/x", 0, 100)
        assertEquals("文章", page.title)
        assertEquals("正文内容", page.content)
        assertEquals("text/html", page.contentType)
        assertEquals("https://a.example/x", page.finalUrl)
        assertEquals("https://a.example/x", page.requestedUrl)
    }

    @Test
    fun `阅读接受纯文本正文`() = runBlocking {
        val tool = FakeTool(pluginToolName("demo.web", "read")) {
            ToolResult.ok("纯文本正文")
        }
        val adapter = PluginWebAdapter.from(plugin(spec()), listOf(tool)).single()
        val page = adapter.readUrl("https://a.example/x", 0, 100)
        assertEquals("纯文本正文", page.content)
        assertEquals("text/plain", page.contentType)
        assertFalse(page.hasMore)
    }

    @Test
    fun `阅读分页由宿主切片`() = runBlocking {
        val body = "0123456789".repeat(5)
        val tool = FakeTool(pluginToolName("demo.web", "read")) {
            ToolResult.ok(body)
        }
        val adapter = PluginWebAdapter.from(plugin(spec()), listOf(tool)).single()
        val page = adapter.readUrl("https://a.example/x", 10, 5)
        assertEquals("01234", page.content)
        assertEquals(10, page.offset)
        assertEquals(50, page.totalChars)
        assertTrue(page.hasMore)
        assertEquals(15, page.nextOffset)
    }

    @Test
    fun `插件缺少声明的工具时给出明确错误`() {
        val adapter = PluginWebAdapter.from(plugin(spec()), emptyList()).single()
        val error = assertThrows(WebAccessException::class.java) {
            runBlocking { adapter.search("q", 5) }
        }
        assertTrue(error.message!!.contains("未提供搜索工具"))
    }
}
