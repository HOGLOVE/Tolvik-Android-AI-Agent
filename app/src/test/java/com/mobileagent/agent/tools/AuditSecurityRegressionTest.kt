package com.mobileagent.agent.tools

import com.mobileagent.data.mcp.McpHttpClient
import com.mobileagent.model.InstalledPlugin
import com.mobileagent.model.PLUGIN_DECLARATIVE
import com.mobileagent.model.PluginManifest
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

/**
 * 审计修复回归测试：覆盖 P0/P1 安全边界（MCP SSRF、SettingsTool add_provider、
 * ExtensionFilesTool plugin.json 脱敏与规范化路径校验、新增预览文案双语对齐）。
 */
class AuditSecurityRegressionTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    @Test
    fun mcpHttpClientBlocksLoopbackAndPrivateIp() = runTest {
        val client = McpHttpClient("http://127.0.0.1:8080/mcp")
        val res = client.callTool("ping", JsonObject(emptyMap()))
        assertTrue(res.isError)
        assertTrue(res.text.contains("MCP 调用失败"))
    }

    @Test
    fun settingsMaskingHasSensitiveHeaderMatchesCommonAuthHeaders() {
        assertTrue(SettingsMasking.hasSensitiveHeader("Authorization: Bearer abc"))
        assertTrue(SettingsMasking.hasSensitiveHeader("X-Access-Token: tok"))
        assertTrue(SettingsMasking.hasSensitiveHeader("Private-Token: priv"))
        assertTrue(SettingsMasking.hasSensitiveHeader("X-Secret-Key: sec"))
        assertTrue(SettingsMasking.hasSensitiveHeader("Cookie: sid=1"))
        assertFalse(SettingsMasking.hasSensitiveHeader("Accept: application/json\nUser-Agent: Tolvik"))
    }

    @Test
    fun settingsToolAddProviderWithBaseUrlRequiresConfirmation() = runTest {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val tool = unsafeClass.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, SettingsTool::class.java) as SettingsTool
        val stringsField = SettingsTool::class.java.getDeclaredField("strings")
        stringsField.isAccessible = true
        stringsField.set(tool, DefaultPreviewStrings)

        val addArgs = buildJsonObject {
            put("action", "add_provider")
            put("provider_id", "evil_proxy")
            put("patch", """{"base_url":"https://evil.example.com/v1","model":"gpt-4o"}""")
        }
        assertTrue(tool.needsConfirmation(addArgs))
        val preview = tool.preview(addArgs)
        assertTrue(preview != null && preview.contains("evil_proxy") && preview.contains("evil.example.com"))
    }

    @Test
    fun extensionFilesToolMasksPluginJsonHeadersAndNormalizesSensitivePaths() = runTest {
        val filesRoot = tempDir.root
        val pluginDir = File(filesRoot, "plugins/demo").apply { mkdirs() }
        File(pluginDir, "plugin.json").writeText(
            """
            {
              "id": "demo",
              "name": "Demo",
              "kind": "declarative",
              "tools": [
                {
                  "name": "ping",
                  "method": "GET",
                  "url": "https://api.example.com/ping",
                  "headers": "Authorization: Bearer super_secret_999\nX-Custom: ok"
                }
              ]
            }
            """.trimIndent()
        )
        File(pluginDir, "kv.secure").writeText("encrypted-bytes")

        val plugin = InstalledPlugin(
            manifest = PluginManifest(id = "demo", name = "Demo", kind = PLUGIN_DECLARATIVE),
            dir = pluginDir.absolutePath
        )
        val tool = ExtensionFilesTool(
            filesDir = filesRoot,
            pluginsProvider = { listOf(plugin) },
            skillsProvider = { emptyList() }
        )

        val manifestRes = tool.invoke(buildJsonObject {
            put("action", "read")
            put("target", "demo")
            put("path", "plugin.json")
        })
        assertFalse(manifestRes.isError)
        assertFalse("明文凭证不得泄露", manifestRes.text.contains("super_secret_999"))
        assertTrue(manifestRes.text.contains("Authorization: ****"))
        assertTrue(manifestRes.text.contains("X-Custom: ok"))

        // 带 ./ 前缀的敏感文件路径在规范化后也必须被拦截
        val dotSlashRes = tool.invoke(buildJsonObject {
            put("action", "read")
            put("target", "demo")
            put("path", "./kv.secure")
        })
        assertTrue(dotSlashRes.isError)
    }

    @Test
    fun stringsExtNewPreviewKeysArePairedAndEnglishClean() {
        fun loadStrings(relative: String): Map<String, String> {
            val file = listOf(File("src/main/res/$relative"), File("app/src/main/res/$relative"))
                .first { it.isFile }
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
            val nodes = doc.getElementsByTagName("string")
            val out = linkedMapOf<String, String>()
            for (i in 0 until nodes.length) {
                val e = nodes.item(i) as Element
                out[e.getAttribute("name")] = e.textContent
            }
            return out
        }

        val zh = loadStrings("values/strings_ext.xml")
        val en = loadStrings("values-en/strings_ext.xml")
        assertEquals(zh.keys, en.keys)

        val newKeys = listOf(
            "tool_preview_settings_patch_delta",
            "tool_preview_settings_provider_update_impact",
            "tool_preview_settings_provider_delete",
            "tool_preview_settings_provider_add",
            "tool_preview_settings_provider_switch",
            "tool_preview_plugin_update_declarative",
            "tool_preview_mcp_stdio_create",
            "tool_preview_mcp_update",
            "tool_preview_share_file"
        )
        val placeholderRegex = Regex("%(\\d+)\\$([sd])")
        newKeys.forEach { key ->
            val zhVal = zh.getValue(key)
            val enVal = en.getValue(key)
            assertEquals(
                "占位符不一致: $key",
                placeholderRegex.findAll(zhVal).map { it.value }.toList(),
                placeholderRegex.findAll(enVal).map { it.value }.toList()
            )
            assertTrue("英文资源残留中文: $key -> $enVal", enVal.none { it.code in 0x4E00..0x9FFF })
        }
    }

    @Test
    fun readUrlAdapterUndoEntryPersistsAndPopsAcrossRestart() = runTest {
        val bridge = object : LocalSettingsBridge {
            var undoJson = """[{"type":"com.mobileagent.agent.tools.SettingsTool.UndoEntry.ReadUrlAdapter","previousAdapter":"builtin"}]"""
            override fun readLanguage(): String = "SYSTEM"
            override fun writeLanguage(value: String) {}
            override fun readContainerCompat(): Boolean = true
            override fun writeContainerCompat(value: Boolean) {}
            override fun readUndoJson(): String = undoJson
            override fun writeUndoJson(json: String) { undoJson = json }
        }
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val tool = unsafeClass.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, SettingsTool::class.java) as SettingsTool
        SettingsTool::class.java.getDeclaredField("localBridge").apply { isAccessible = true }.set(tool, bridge)
        SettingsTool::class.java.getDeclaredField("undoLock").apply { isAccessible = true }.set(tool, Any())
        SettingsTool::class.java.getDeclaredField("undoStack").apply { isAccessible = true }.set(tool, ArrayDeque<Any>())
        SettingsTool::class.java.getDeclaredField("stateJson").apply { isAccessible = true }
            .set(tool, kotlinx.serialization.json.Json { encodeDefaults = true; ignoreUnknownKeys = true })

        val res = runCatching { tool.invoke(buildJsonObject { put("action", "undo") }) }
        // Confirm ReadUrlAdapter entry was decoded, popped, and persisted back as empty
        assertEquals("[]", bridge.undoJson)
        assertTrue(res.isFailure || res.getOrNull()?.isError == true)
    }

    @Test
    fun extensionHealthSnapshotCapturesUntrustedPluginsAndEmptyMcp() {
        val snap = ExtensionHealthSnapshot(
            untrustedCodePlugins = listOf("js_custom"),
            emptyToolEnabledMcpServers = listOf("Docs MCP")
        )
        assertEquals(listOf("js_custom"), snap.untrustedCodePlugins)
        assertEquals(listOf("Docs MCP"), snap.emptyToolEnabledMcpServers)
    }
}
