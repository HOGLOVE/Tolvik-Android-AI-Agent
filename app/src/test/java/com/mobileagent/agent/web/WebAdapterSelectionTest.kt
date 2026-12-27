package com.mobileagent.agent.web

import com.mobileagent.agent.AgentTool
import com.mobileagent.agent.pluginToolName
import com.mobileagent.model.InstalledPlugin
import com.mobileagent.model.PLUGIN_DECLARATIVE
import com.mobileagent.model.PluginManifest
import com.mobileagent.model.PluginWebSpec
import com.mobileagent.model.ToolResult
import com.mobileagent.model.WebCapabilities
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.23.35 整合修复 R-03 / 测试 44–45：
 * Read URL 适配器选择不再依赖列表顺序；插件专属读取器按站点匹配/用户首选被选中，
 * 内置安全读取器只作兜底；失败不静默转发。
 */
class WebAdapterSelectionTest {

    private class FakeAdapter(
        override val id: String,
        override val displayName: String,
        private val search: Boolean = false,
        private val read: Boolean = false,
        override val priority: Int = 0,
        private val hosts: List<String> = emptyList()
    ) : WebAccessAdapter {
        override val capabilities = WebCapabilities(
            supportsSearch = search,
            supportsReadUrl = read,
            supportsPagination = read,
            supportsResultReference = true
        )

        override fun canReadUrl(url: String): Boolean {
            if (hosts.isEmpty()) return true
            val host = runCatching { java.net.URI(url).host }.getOrNull()?.lowercase() ?: return false
            return hosts.any { host == it || host.endsWith(".$it") }
        }
    }

    @Test
    fun `插件读取器按站点匹配优先于内置兜底`() {
        val builtin = FakeAdapter("builtin:read", "内置", read = true, priority = 0)
        val plugin = FakeAdapter(
            "plugin:auth", "认证读取", read = true, priority = 50, hosts = listOf("private.example")
        )
        val registry = WebAccessRegistry(listOf(builtin, plugin))

        val selected = registry.selectReadUrl("https://private.example/doc")
        assertEquals("plugin:auth", selected?.adapter?.id)
        assertEquals("matched", selected?.reason)

        val fallback = registry.selectReadUrl("https://public.example/doc")
        assertEquals("builtin:read", fallback?.adapter?.id)
        assertEquals("fallback", fallback?.reason)
    }

    @Test
    fun `用户首选适配器优先于优先级与站点匹配`() {
        val builtin = FakeAdapter("builtin:read", "内置", read = true, priority = 0)
        val plugin = FakeAdapter(
            "plugin:auth", "认证读取", read = true, priority = 50, hosts = listOf("private.example")
        )
        val registry = WebAccessRegistry(listOf(builtin, plugin))

        val selected = registry.selectReadUrl("https://other.example/doc", "plugin:auth")
        assertEquals("plugin:auth", selected?.adapter?.id)
        // 行为不变（首选仍生效），但诊断必须如实反映「站点不匹配」，
        // 否则日志会把越界首选误报成按站点匹配成功。
        assertEquals("preferred-unmatched", selected?.reason)

        val matched = registry.selectReadUrl("https://private.example/doc", "plugin:auth")
        assertEquals("plugin:auth", matched?.adapter?.id)
        assertEquals("preferred", matched?.reason)
    }

    @Test
    fun `首选 id 不存在时回退到自动选择`() {
        val builtin = FakeAdapter("builtin:read", "内置", read = true, priority = 0)
        val registry = WebAccessRegistry(listOf(builtin))
        val selected = registry.selectReadUrl("https://example.com/", "missing:id")
        assertEquals("builtin:read", selected?.adapter?.id)
        assertEquals("priority", selected?.reason)
    }

    @Test
    fun `搜索适配器同样按优先级选择`() {
        val ddg = FakeAdapter("builtin:duckduckgo", "DDG", search = true, priority = 0)
        val plugin = FakeAdapter("plugin:search", "插件搜索", search = true, priority = 50)
        val registry = WebAccessRegistry(listOf(ddg, plugin))
        assertEquals("plugin:search", registry.selectSearch()?.adapter?.id)
        // 用户首选不存在时回到优先级最高者。
        assertEquals("plugin:search", registry.selectSearch("missing")?.adapter?.id)
    }

    @Test
    fun `同优先级时插件优先于内置`() {
        val builtin = FakeAdapter("builtin:read", "内置", read = true, priority = 10)
        val plugin = FakeAdapter("plugin:read", "插件", read = true, priority = 10)
        val registry = WebAccessRegistry(listOf(builtin, plugin))
        assertEquals("plugin:read", registry.selectReadUrl("https://example.com/")?.adapter?.id)
    }

    @Test
    fun `没有匹配的读取器时返回 null 而不是硬塞内置`() {
        val plugin = FakeAdapter(
            "plugin:auth", "认证读取", read = true, priority = 50, hosts = listOf("private.example")
        )
        val registry = WebAccessRegistry(listOf(plugin))
        assertNull(registry.selectReadUrl("https://other.example/"))
    }

    @Test
    fun `同优先级插件按稳定 id 决胜而不是注册顺序`() {
        val a = FakeAdapter("plugin:a", "A", read = true, priority = 50, hosts = listOf("example.com"))
        val b = FakeAdapter("plugin:b", "B", read = true, priority = 50, hosts = listOf("example.com"))

        val forward = WebAccessRegistry(listOf(a, b)).selectReadUrl("https://example.com/doc")
        val reverse = WebAccessRegistry(listOf(b, a)).selectReadUrl("https://example.com/doc")

        assertEquals(forward?.adapter?.id, reverse?.adapter?.id)
        assertEquals("plugin:b", forward?.adapter?.id)
    }

    @Test
    fun `空注册表返回 null`() {
        assertNull(WebAccessRegistry.EMPTY.selectSearch())
        assertNull(WebAccessRegistry.EMPTY.selectReadUrl("https://example.com/"))
        assertFalse(WebAccessRegistry.EMPTY.capabilities().available)
    }

    // ---- 插件 manifest 的站点声明 ----

    private class FakeTool(override val name: String) : AgentTool {
        override val description = "fake"
        override fun properties(): JsonObject = buildJsonObject {}
        override suspend fun invoke(args: JsonObject): ToolResult =
            ToolResult.ok("""{"title":"t","content":"正文","content_type":"text/plain"}""")
    }

    private fun plugin(readHosts: List<String>): InstalledPlugin = InstalledPlugin(
        manifest = PluginManifest(
            id = "auth.reader",
            name = "认证读取器",
            kind = PLUGIN_DECLARATIVE,
            web = PluginWebSpec(
                supportsReadUrl = true,
                supportsSearch = false,
                readUrlTool = "read",
                readUrlHosts = readHosts,
                priority = 80
            )
        ),
        enabled = true,
        trusted = true
    )

    @Test
    fun `插件读取器只在声明的站点参与自动路由`() {
        val p = plugin(listOf("secure.example", "*.corp.example"))
        val adapter = PluginWebAdapter.from(
            p,
            listOf(FakeTool(pluginToolName("auth.reader", "read")))
        ).single()

        assertTrue(adapter.canReadUrl("https://secure.example/doc"))
        assertTrue(adapter.canReadUrl("https://a.corp.example/doc"))
        assertFalse(adapter.canReadUrl("https://other.example/doc"))
        assertEquals(80, adapter.priority)
    }

    @Test
    fun `未声明站点的插件读取器不参与自动路由但可被显式首选`() = runBlocking {
        val p = plugin(emptyList())
        val adapter = PluginWebAdapter.from(
            p,
            listOf(FakeTool(pluginToolName("auth.reader", "read")))
        ).single()
        assertFalse(adapter.canReadUrl("https://secure.example/doc"))

        val builtin = FakeAdapter("builtin:read", "内置", read = true, priority = 0)
        val registry = WebAccessRegistry(listOf(builtin, adapter))
        assertEquals("builtin:read", registry.selectReadUrl("https://secure.example/doc")?.adapter?.id)
        assertEquals(
            "plugin:auth.reader",
            registry.selectReadUrl("https://secure.example/doc", "plugin:auth.reader")?.adapter?.id
        )
    }

    // ---- 设置页的读取器选项（R-05）----

    @Test
    fun `设置页选项按优先级展示且只含读取器`() {
        val builtin = FakeAdapter("builtin:read", "内置", read = true, priority = 0)
        val b = FakeAdapter("plugin:b", "B", read = true, priority = 50)
        val a = FakeAdapter("plugin:a", "A", read = true, priority = 50)
        // 只声明搜索的适配器不得出现在读取器列表里
        val searchOnly = FakeAdapter("plugin:search", "S", search = true, priority = 90)
        val adapters = listOf(searchOnly, b, builtin, a)

        val options = readUrlAdapterOptions(adapters)
        assertEquals(listOf("plugin:a", "plugin:b", "builtin:read"), options.map { it.id })
        // 自动选择的胜出者必须在候选里（列表顺序不等于胜出判定，UI 不得把首项当落点）
        val auto = WebAccessRegistry(adapters).selectReadUrl("https://x.example/")?.adapter?.id
        assertTrue("自动选择结果必须可在设置页找到", options.any { it.id == auto })
    }

    @Test
    fun `设置页读取器选项不加载插件代码`() {
        var loads = 0
        val source = com.mobileagent.agent.PluginToolSource(
            pluginsProvider = { listOf(plugin(listOf("secure.example"))) },
            loader = {
                loads++
                emptyList()
            }
        )

        val options = source.webAdapterOptions()
        assertEquals("枚举选项不得触碰插件加载器", 0, loads)
        assertEquals(listOf("plugin:auth.reader"), options.map { it.id })
        assertEquals(80, options.single().priority)

        // 对照：运行时枚举本来就要加载（选项与运行时分属两条路径）
        source.webAdapters()
        assertEquals(1, loads)
    }

    @Test
    fun `声明读取能力但漏填工具名的插件不得出现在设置页`() {
        // 只声明搜索 + 半截读取声明：available=true（搜索可用），但读取能力实际为 false。
        val ghost = InstalledPlugin(
            manifest = PluginManifest(
                id = "ghost.reader",
                name = "幽灵读取器",
                kind = PLUGIN_DECLARATIVE,
                web = PluginWebSpec(
                    supportsSearch = true,
                    searchTool = "search",
                    supportsReadUrl = true,
                    readUrlTool = ""
                )
            ),
            enabled = true,
            trusted = true
        )
        val source = com.mobileagent.agent.PluginToolSource({ listOf(ghost) }, { emptyList() })

        assertTrue(
            "运行时能力必须与 setting 页同口径",
            source.webAdapters().none { it.capabilities.supportsReadUrl }
        )
        assertTrue(
            "设置页不能列出永远不会被选中的读取器",
            source.webAdapterOptions().isEmpty()
        )
    }
}
