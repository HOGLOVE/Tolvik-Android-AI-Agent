package com.mobileagent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginConvertTest {

    private val manifest = """
        { "id": "windows_control", "name": "Windows 控制", "version": "2.0", "description": "示例包" }
    """.trimIndent()

    @Test
    fun convertsToolsWithStaticHttpUrl() {
        val script = """
            const BASE = "https://pc.example.com/api";
            const METADATA = {
              tools: [
                {
                  name: "screenshot",
                  description: "截取屏幕",
                  parameters: { type: "object", properties: { monitor: { type: "integer" } } }
                }
              ]
            };
        """.trimIndent()

        val plugin = convertExternalToolPkg(mapOf("manifest.json" to manifest, "main.js" to script))!!

        assertEquals("windows_control", plugin.id)
        assertEquals("Windows 控制", plugin.name)
        assertEquals("2.0", plugin.version)
        assertEquals(1, plugin.tools.size)
        val tool = plugin.tools.first()
        assertEquals("screenshot", tool.name)
        assertEquals("截取屏幕", tool.description)
        assertEquals("https://pc.example.com/api", tool.url)
        assertTrue(tool.parametersJson.contains("monitor"))
    }

    @Test
    fun marksPlaceholderWhenNoUrl() {
        val script = """
            exports.METADATA = {
              tools: [ { name: "do_thing", description: "执行宿主操作", inputSchema: { type: "object" } } ]
            };
        """.trimIndent()

        val plugin = convertExternalToolPkg(mapOf("manifest.json" to manifest, "main.js" to script))!!

        val tool = plugin.tools.first()
        assertEquals("do_thing", tool.name)
        assertTrue(tool.url.isBlank())
        assertTrue(tool.description.startsWith("[需补实现]"))
    }

    @Test
    fun extractsSkillMarkdown() {
        val files = mapOf(
            "manifest.json" to manifest,
            "SKILL.md" to "---\nname: x\n---\nbody"
        )
        assertEquals("---\nname: x\n---\nbody", extractedSkill(files))
    }

    @Test
    fun returnsNullWithoutManifest() {
        assertNull(convertExternalToolPkg(mapOf("main.js" to "var a = 1")))
    }
}
