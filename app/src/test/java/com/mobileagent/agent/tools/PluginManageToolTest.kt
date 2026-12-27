package com.mobileagent.agent.tools

import com.mobileagent.agent.extension.PluginFileEntry
import com.mobileagent.model.InstalledPlugin
import com.mobileagent.model.PLUGIN_DECLARATIVE
import com.mobileagent.model.PLUGIN_JS
import com.mobileagent.model.PluginManifest
import com.mobileagent.model.PluginToolSpec
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginManageToolTest {

    private class FakeBackend(initial: List<InstalledPlugin>) : PluginManagementBackend {
        val items = initial.toMutableList()

        override fun installedPlugins(): List<InstalledPlugin> = items.toList()

        override suspend fun listFiles(id: String): List<PluginFileEntry> =
            listOf(PluginFileEntry("manifest.json", 128L, readable = true))

        override suspend fun setEnabled(plugin: InstalledPlugin, enabled: Boolean) {
            val idx = items.indexOfFirst { it.manifest.id == plugin.manifest.id }
            if (idx >= 0) items[idx] = plugin.copy(enabled = enabled)
        }

        override suspend fun uninstall(id: String) {
            items.removeAll { it.manifest.id == id }
        }
    }

    private fun samplePlugins() = listOf(
        InstalledPlugin(
            manifest = PluginManifest(
                id = "weather",
                name = "Weather",
                version = "1.0.0",
                kind = PLUGIN_DECLARATIVE,
                tools = listOf(PluginToolSpec(name = "get", url = "https://example.com"))
            ),
            enabled = false,
            trusted = true
        ),
        InstalledPlugin(
            manifest = PluginManifest(
                id = "js-demo",
                name = "JS Demo",
                version = "0.1.0",
                kind = PLUGIN_JS
            ),
            enabled = false,
            trusted = false
        )
    )

    @Test
    fun `needsConfirmation 仅对已存在插件的 uninstall 为 true`() = runBlocking {
        val tool = PluginManageTool(FakeBackend(samplePlugins()))
        assertTrue(tool.confirmPerCall)
        assertTrue(
            tool.needsConfirmation(
                buildJsonObject {
                    put("action", JsonPrimitive("uninstall"))
                    put("id", JsonPrimitive("weather"))
                }
            )
        )
        assertFalse(
            "不存在的插件不应弹确认卡",
            tool.needsConfirmation(
                buildJsonObject {
                    put("action", JsonPrimitive("uninstall"))
                    put("id", JsonPrimitive("missing"))
                }
            )
        )
        assertFalse(tool.needsConfirmation(buildJsonObject { put("action", JsonPrimitive("list")) }))
        assertFalse(tool.needsConfirmation(buildJsonObject { put("action", JsonPrimitive("info")) }))
        assertFalse(tool.needsConfirmation(buildJsonObject { put("action", JsonPrimitive("set_enabled")) }))
    }

    @Test
    fun `list 与 info 返回插件摘要与详情`() = runBlocking {
        val tool = PluginManageTool(FakeBackend(samplePlugins()))
        val listRes = tool.invoke(buildJsonObject { put("action", JsonPrimitive("list")) })
        assertFalse(listRes.isError)
        assertTrue(listRes.text.contains("Weather"))
        assertTrue(listRes.text.contains("JS Demo"))

        val infoRes = tool.invoke(
            buildJsonObject {
                put("action", JsonPrimitive("info"))
                put("id", JsonPrimitive("weather"))
            }
        )
        assertFalse(infoRes.isError)
        assertTrue(infoRes.text.contains("weather"))
        assertTrue(infoRes.text.contains("manifest.json"))
    }

    @Test
    fun `set_enabled 阻止启用未信任的代码插件且放行声明式插件`() = runBlocking {
        val backend = FakeBackend(samplePlugins())
        val tool = PluginManageTool(backend)

        val blocked = tool.invoke(
            buildJsonObject {
                put("action", JsonPrimitive("set_enabled"))
                put("id", JsonPrimitive("js-demo"))
                put("enabled", JsonPrimitive(true))
            }
        )
        assertTrue(blocked.isError)
        assertFalse(backend.items.first { it.manifest.id == "js-demo" }.enabled)

        val ok = tool.invoke(
            buildJsonObject {
                put("action", JsonPrimitive("set_enabled"))
                put("id", JsonPrimitive("weather"))
                put("enabled", JsonPrimitive(true))
            }
        )
        assertFalse(ok.isError)
        assertTrue(backend.items.first { it.manifest.id == "weather" }.enabled)
    }

    @Test
    fun `trust 与 edit_code 触发 PROPOSE 拒绝`() = runBlocking {
        val tool = PluginManageTool(FakeBackend(samplePlugins()))
        val r1 = tool.invoke(buildJsonObject { put("action", JsonPrimitive("trust")) })
        val r2 = tool.invoke(buildJsonObject { put("action", JsonPrimitive("edit_code")) })
        assertTrue(r1.isError)
        assertTrue(r2.isError)
    }

    @Test
    fun `uninstall 与 preview 正常工作`() = runBlocking {
        val backend = FakeBackend(samplePlugins())
        val tool = PluginManageTool(backend)

        val preview = tool.preview(
            buildJsonObject {
                put("action", JsonPrimitive("uninstall"))
                put("id", JsonPrimitive("weather"))
            }
        )
        assertNotNull(preview)
        assertTrue(preview!!.contains("Weather"))
        assertNull(tool.preview(buildJsonObject { put("action", JsonPrimitive("list")) }))

        val res = tool.invoke(
            buildJsonObject {
                put("action", JsonPrimitive("uninstall"))
                put("id", JsonPrimitive("weather"))
            }
        )
        assertFalse(res.isError)
        assertFalse(backend.items.any { it.manifest.id == "weather" })
    }
}
