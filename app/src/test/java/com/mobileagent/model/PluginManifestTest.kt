package com.mobileagent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginManifestTest {

    @Test
    fun parsesDeclarativeManifest() {
        val raw = """
            {
              "id": "weather",
              "name": "天气",
              "version": "1.2",
              "kind": "declarative",
              "prompt": "可用天气工具",
              "tools": [
                { "name": "get_weather", "method": "GET", "url": "https://x/?city={city}" }
              ]
            }
        """.trimIndent()

        val manifest = parsePluginManifest(raw)!!

        assertEquals("weather", manifest.id)
        assertEquals("天气", manifest.name)
        assertEquals("1.2", manifest.version)
        assertEquals(PLUGIN_DECLARATIVE, manifest.kind)
        assertEquals(1, manifest.tools.size)
        assertEquals("get_weather", manifest.tools.first().name)
    }

    @Test
    fun defaultsKindToDeclarative() {
        val manifest = parsePluginManifest("""{"id":"a","name":"A"}""")!!
        assertEquals(PLUGIN_DECLARATIVE, manifest.kind)
        assertTrue(manifest.tools.isEmpty())
        assertEquals("", manifest.toolPrefix)
    }

    @Test
    fun parsesOptionalToolPrefix() {
        val manifest = parsePluginManifest("""{"id":"wb.hub","name":"H","toolPrefix":"hub"}""")!!
        assertEquals("hub", manifest.toolPrefix)
        // 旧备份/旧清单缺该字段时能正常反序列化（默认空 → 回落 ID 前 4 位历史规则）
        val legacy = parsePluginManifest("""{"id":"wb.hub","name":"H"}""")!!
        assertEquals("", legacy.toolPrefix)
    }

    @Test
    fun rejectsMissingFields() {
        assertNull(parsePluginManifest("""{"name":"无 id"}"""))
        assertNull(parsePluginManifest("""{"id":"x"}"""))
        assertNull(parsePluginManifest("not json"))
    }
}
