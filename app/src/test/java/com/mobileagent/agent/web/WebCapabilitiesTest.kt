package com.mobileagent.agent.web

import com.mobileagent.model.WebCapabilities
import com.mobileagent.net.DeepSeekNativeToolAdapter
import com.mobileagent.net.NativeToolAdapters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.23.35 任务书 3.3.1 / 四.13–14 / 四.26：
 * 通用能力声明解析、合并与原生/内置适配器声明。
 */
class WebCapabilitiesTest {

    @Test
    fun `解析 snake_case 能力声明`() {
        val parsed = WebCapabilities.parse(
            """{"supports_search":true,"supports_read_url":true,"supports_pagination":true,
               "supports_result_reference":true,"supported_content_types":["text/html","TEXT/PLAIN"],
               "max_result_size":12000}"""
        )
        assertTrue(parsed.supportsSearch)
        assertTrue(parsed.supportsReadUrl)
        assertTrue(parsed.supportsPagination)
        assertTrue(parsed.supportsResultReference)
        assertEquals(setOf("text/html", "text/plain"), parsed.supportedContentTypes)
        assertEquals(12000, parsed.maxResultSize)
        assertTrue(parsed.available)
    }

    @Test
    fun `解析 camelCase 能力声明`() {
        val parsed = WebCapabilities.parse(
            """{"supportsSearch":true,"supportsReadUrl":false,"supportedContentTypes":["text/markdown"]}"""
        )
        assertTrue(parsed.supportsSearch)
        assertFalse(parsed.supportsReadUrl)
        assertEquals(setOf("text/markdown"), parsed.supportedContentTypes)
    }

    @Test
    fun `缺失或非法声明一律视为不支持`() {
        assertEquals(WebCapabilities.NONE, WebCapabilities.parse(null))
        assertEquals(WebCapabilities.NONE, WebCapabilities.parse(""))
        assertEquals(WebCapabilities.NONE, WebCapabilities.parse("not-json"))
        assertEquals(WebCapabilities.NONE, WebCapabilities.parse("[]"))
        assertFalse(WebCapabilities.NONE.available)
    }

    @Test
    fun `合并能力取或、并集与最大上限`() {
        val a = WebCapabilities(
            supportsSearch = true,
            supportedContentTypes = setOf("text/html"),
            maxResultSize = 1000
        )
        val b = WebCapabilities(
            supportsReadUrl = true,
            supportsPagination = true,
            supportedContentTypes = setOf("text/plain"),
            maxResultSize = 5000
        )
        val merged = a.merge(b)
        assertTrue(merged.supportsSearch)
        assertTrue(merged.supportsReadUrl)
        assertTrue(merged.supportsPagination)
        assertEquals(setOf("text/html", "text/plain"), merged.supportedContentTypes)
        assertEquals(5000, merged.maxResultSize)
    }

    @Test
    fun `内置 Read URL 适配器声明读取、分页与引用`() {
        val caps = BuiltinReadUrlAdapter().capabilities
        assertFalse(caps.supportsSearch)
        assertTrue(caps.supportsReadUrl)
        assertTrue(caps.supportsPagination)
        assertTrue(caps.supportsResultReference)
        assertTrue("text/html" in caps.supportedContentTypes)
    }

    @Test
    fun `DeepSeek Flash 原生能力声明包含搜索与阅读`() {
        val adapter = NativeToolAdapters.find("deepseek")!!
        val caps = adapter.webCapabilities("deepseek-flash")
        assertTrue(caps.supportsSearch)
        assertTrue(caps.supportsReadUrl)
        assertFalse(caps.supportsPagination)
        assertFalse(caps.supportsResultReference)
        assertTrue(deepSeekUnsupportedModelHasNoCapabilities(adapter))
    }

    private fun deepSeekUnsupportedModelHasNoCapabilities(adapter: com.mobileagent.net.NativeToolAdapter): Boolean =
        adapter.webCapabilities("deepseek-chat") == WebCapabilities.NONE

    @Test
    fun `不支持联网能力的旧供应商不受影响`() {
        assertNull(NativeToolAdapters.find("openai"))
        val registry = WebAccessRegistry.EMPTY
        assertNull(registry.searchAdapter())
        assertNull(registry.readUrlAdapter())
        assertFalse(registry.capabilities().available)
    }

    @Test
    fun `注册表按声明选择适配器`() {
        val readOnly = BuiltinReadUrlAdapter()
        val registry = WebAccessRegistry(listOf(readOnly))
        assertNull(registry.searchAdapter())
        assertEquals(readOnly, registry.readUrlAdapter())
        assertTrue(registry.capabilities().supportsReadUrl)
    }
}
