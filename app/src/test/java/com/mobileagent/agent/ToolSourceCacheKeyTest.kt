package com.mobileagent.agent

import com.mobileagent.model.InstalledPlugin
import com.mobileagent.model.McpServerConfig
import com.mobileagent.model.PLUGIN_JS
import com.mobileagent.model.PluginManifest
import com.mobileagent.model.PluginWebSpec
import com.mobileagent.model.SkillConfig
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.serialization.json.JsonObject

/**
 * 工具实例缓存的失效判据。
 *
 * 回归点：缓存原先直接比 `List<ToolSource>`，只有 [BuiltinToolSource] 覆写了 equals，
 * 于是装了任一 MCP / 技能 / 插件后缓存永久失效，每轮对话都重建全部工具对象。
 */
class ToolSourceCacheKeyTest {

    private class NamedTool(override val name: String) : AgentTool {
        override val description = ""
        override fun properties(): JsonObject = JsonObject(emptyMap())
        override suspend fun invoke(args: JsonObject) = com.mobileagent.model.ToolResult.ok("")
    }

    private fun plugin(id: String) = InstalledPlugin(
        manifest = PluginManifest(id = id, name = id),
        enabled = true
    )

    @Test
    fun `插件来源内容不变时指纹相等`() {
        val a = PluginToolSource({ listOf(plugin("p1")) }) { listOf(NamedTool("plg_p1_x")) }
        val b = PluginToolSource({ listOf(plugin("p1")) }) { listOf(NamedTool("plg_p1_x")) }
        assertEqualsFingerprint(a, b)
    }

    @Test
    fun `插件启停或新增时指纹变化`() {
        val before = PluginToolSource({ listOf(plugin("p1")) }) { emptyList() }
        val after = PluginToolSource({ listOf(plugin("p1"), plugin("p2")) }) { emptyList() }
        assertFalse(before.cacheKey() == after.cacheKey())
    }

    @Test
    fun `未信任代码插件的联网能力不参与指纹，信任后指纹变化`() {
        val web = PluginWebSpec(supportsReadUrl = true, readUrlTool = "read", readUrlHosts = listOf("example.com"))
        var trusted = false
        val plugin = InstalledPlugin(
            manifest = PluginManifest(id = "p1", name = "p1", kind = PLUGIN_JS, web = web),
            enabled = true,
            trusted = false
        )
        val source = PluginToolSource({ listOf(plugin.copy(trusted = trusted)) }) { emptyList() }

        assertTrue("未信任的代码插件不得产出联网适配器", source.webAdapters().isEmpty())
        val before = source.webAdapterFingerprint()

        trusted = true
        assertFalse("信任状态变化必须让缓存键失效", before == source.webAdapterFingerprint())
        assertTrue("信任后应产出联网适配器", source.webAdapters().isNotEmpty())
    }

    @Test
    fun `技能正文改动时指纹变化`() {
        var skills = listOf(SkillConfig(id = "s1", name = "s1", content = "A"))
        val source = SkillToolSource { skills }
        val first = source.cacheKey()
        skills = listOf(SkillConfig(id = "s1", name = "s1", content = "B"))
        assertFalse(first == source.cacheKey())
    }

    @Test
    fun `MCP 服务配置相同则指纹相等，工具清单不同则不等`() {
        val server = McpServerConfig(id = "m1", name = "m1")
        assertEqualsFingerprint(
            McpToolSource(server, FakeConnection()),
            McpToolSource(server, FakeConnection())
        )
        val changed = server.copy(name = "m2")
        assertFalse(McpToolSource(server, FakeConnection()).cacheKey() ==
            McpToolSource(changed, FakeConnection()).cacheKey())
    }

    @Test
    fun `注册表在扩展来源内容不变时复用工具实例`() {
        var plugins = listOf(plugin("p1"))
        var builtCount = 0
        // 内置工具列表必须在 provider 外构造：否则每次调用 sourcesProvider 都会新建
        // NamedTool 实例，指纹自然不等（真实路径里 builtinTools 也是惰性单例）
        val builtinTools = listOf(NamedTool("builtin_1"))
        val registry = ToolRegistry {
            listOf(BuiltinToolSource(builtinTools)) +
                listOf(
                    PluginToolSource({ plugins }) {
                        builtCount++
                        listOf(NamedTool("plg_p1_x"))
                    }
                )
        }
        val first = registry.all()
        // 调用方每次都新建 Source 实例（真实路径就是这样），但内容没变
        val second = registry.all()
        assertSame("内容未变必须命中缓存", first, second)
        assertTrue("插件工具只应被加载一次，实际 $builtCount", builtCount == 1)

        // 内容变了必须重建：两个插件各加载一次，累计 1 + 2 = 3
        plugins = listOf(plugin("p1"), plugin("p2"))
        registry.all()
        assertTrue("来源变了必须重建，实际加载次数 $builtCount", builtCount >= 3)
    }

    private fun assertEqualsFingerprint(a: ToolSource, b: ToolSource) {
        assertTrue("${a.id}/${b.id} 的内容指纹应相等", a.cacheKey() == b.cacheKey())
    }

    private class FakeConnection : com.mobileagent.data.mcp.McpConnection {
        override suspend fun listTools(): List<com.mobileagent.model.McpToolDef> = emptyList()
        override suspend fun callTool(
            name: String,
            args: JsonObject
        ): com.mobileagent.model.ToolResult = com.mobileagent.model.ToolResult.ok("")
    }
}
