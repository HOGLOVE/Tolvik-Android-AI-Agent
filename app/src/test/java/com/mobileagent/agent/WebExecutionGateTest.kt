package com.mobileagent.agent

import com.mobileagent.agent.tools.ReadUrlTool
import com.mobileagent.agent.tools.WebSearchTool
import com.mobileagent.agent.web.WebAccessAdapter
import com.mobileagent.agent.web.WebAccessRegistry
import com.mobileagent.agent.web.WebReadResponse
import com.mobileagent.agent.web.WebSearchItem
import com.mobileagent.agent.web.WebSearchResponse
import com.mobileagent.model.AppSettings
import com.mobileagent.model.PersonaEntity
import com.mobileagent.model.WebCapabilities
import com.mobileagent.model.effectiveSettings
import java.net.InetAddress
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.23.35 整合修复 T07 / 测试 46–50：
 * 联网总开关必须在「工具发现层」和「执行入口层」同时生效；直接 invoke、
 * 动态开关与子 Agent 继承都不能绕过。
 */
class WebExecutionGateTest {

    private companion object {
        /** 固定公网地址：公共安全入口会做解析阶段校验，单测不得依赖真实 DNS。 */
        val PUBLIC_ADDRESS: InetAddress = InetAddress.getByName("93.184.216.34")
    }

    private class CountingAdapter : WebAccessAdapter {
        override val id = "fake:counting"
        override val displayName = "计数适配器"
        override val capabilities = WebCapabilities(supportsSearch = true, supportsReadUrl = true)
        var searchCalls = 0
        var readCalls = 0

        override suspend fun search(query: String, limit: Int): WebSearchResponse {
            searchCalls++
            return WebSearchResponse(query, listOf(WebSearchItem("t", "https://e.example/")), displayName)
        }

        override suspend fun readUrl(url: String, offset: Int, maxChars: Int): WebReadResponse {
            readCalls++
            return WebReadResponse(url, url, "t", "text/plain", "正文", 0, 2, displayName)
        }
    }

    private fun searchJson() = buildJsonObject { put("query", "q") }
    private fun readJson() = buildJsonObject { put("url", "https://e.example/") }

    @Test
    fun `联网关闭时 web_search 直接 invoke 被拒绝且不调用适配器`() = runBlocking {
        val adapter = CountingAdapter()
        val tool = WebSearchTool(WebAccessRegistry(listOf(adapter)), enabled = { false })
        val result = tool.invoke(searchJson())
        assertTrue(result.isError)
        assertTrue(result.text.contains("联网功能已关闭"))
        assertEquals(0, adapter.searchCalls)
    }

    @Test
    fun `联网关闭时 read_url 直接 invoke 被拒绝且不调用适配器`() = runBlocking {
        val adapter = CountingAdapter()
        val tool = ReadUrlTool(
            WebAccessRegistry(listOf(adapter)),
            enabled = { false },
            hostResolver = { listOf(PUBLIC_ADDRESS) }
        )
        val result = tool.invoke(readJson())
        assertTrue(result.isError)
        assertTrue(result.text.contains("联网功能已关闭"))
        assertEquals(0, adapter.readCalls)
    }

    @Test
    fun `开关动态变化无需重建工具即可生效`() = runBlocking {
        val adapter = CountingAdapter()
        var on = true
        val registry = WebAccessRegistry(listOf(adapter))
        val search = WebSearchTool(registry, enabled = { on })
        val read = ReadUrlTool(registry, enabled = { on }, hostResolver = { listOf(PUBLIC_ADDRESS) })

        assertTrue(!search.invoke(searchJson()).isError)
        assertTrue(!read.invoke(readJson()).isError)
        assertEquals(1, adapter.searchCalls)
        assertEquals(1, adapter.readCalls)

        on = false
        assertTrue(search.invoke(searchJson()).isError)
        assertTrue(read.invoke(readJson()).isError)
        assertEquals("关闭后不得再访问适配器", 1, adapter.searchCalls)
        assertEquals("关闭后不得再访问适配器", 1, adapter.readCalls)
    }

    @Test
    fun `工具发现层在联网关闭时不暴露工具`() {
        val adapter = CountingAdapter()
        val source = WebToolSource({ listOf(adapter) }, enabled = { false })
        assertEquals(emptyList<String>(), source.tools().map { it.name })
    }

    @Test
    fun `联网开启且有能力时暴露统一工具`() {
        val adapter = CountingAdapter()
        val source = WebToolSource({ listOf(adapter) }, enabled = { true })
        assertEquals(setOf("web_search", "read_url"), source.tools().map { it.name }.toSet())
    }

    @Test
    fun `旧版本迁移不擅自开启联网工具`() {
        assertEquals(emptySet<String>(), WebToolMigrationPolicy.toolsToGrant(false))
        assertEquals(
            setOf("web_search", "read_url"),
            WebToolMigrationPolicy.toolsToGrant(true)
        )
    }

    @Test
    fun `首选适配器变化会更新缓存键`() {
        val adapter = CountingAdapter()
        var preferred = ""
        val source = WebToolSource(
            adaptersProvider = { listOf(adapter) },
            enabled = { true },
            preferredReadAdapterId = { preferred }
        )
        val before = source.cacheKey()
        preferred = adapter.id
        assertNotEquals(before, source.cacheKey())
    }

    @Test
    fun `首选读取器失败不会静默转发给内置适配器`() = runBlocking {
        var builtinCalls = 0
        val builtin = object : WebAccessAdapter {
            override val id = "builtin:read"
            override val displayName = "内置"
            override val capabilities = WebCapabilities(supportsReadUrl = true)
            override suspend fun readUrl(url: String, offset: Int, maxChars: Int): WebReadResponse {
                builtinCalls++
                return WebReadResponse(url, url, "", "text/plain", "内置正文", 0, 4, displayName)
            }
        }
        val failing = object : WebAccessAdapter {
            override val id = "plugin:failed"
            override val displayName = "会失败的插件"
            override val capabilities = WebCapabilities(supportsReadUrl = true)
            override suspend fun readUrl(url: String, offset: Int, maxChars: Int): WebReadResponse =
                throw com.mobileagent.agent.web.WebAccessException("认证已过期")
        }
        val tool = ReadUrlTool(
            registry = WebAccessRegistry(listOf(builtin, failing)),
            enabled = { true },
            preferredAdapterId = { "plugin:failed" },
            hostResolver = { listOf(PUBLIC_ADDRESS) }
        )
        val result = tool.invoke(readJson())
        assertTrue(result.isError)
        assertTrue(result.text.contains("认证已过期"))
        assertEquals("失败后不得转发给其他适配器", 0, builtinCalls)
    }

    @Test
    fun `子 Agent 继承父级联网关闭状态`() {
        val base = AppSettings(searchEnabled = false)
        val persona = PersonaEntity(
            id = 1,
            name = "p",
            systemPrompt = "",
            createdAt = 0,
            updatedAt = 0
        )
        assertEquals(false, effectiveSettings(base, persona).searchEnabled)
    }

    @Test
    fun `子 Agent 继承父级联网开启状态`() {
        val base = AppSettings(searchEnabled = true)
        assertEquals(true, effectiveSettings(base, null).searchEnabled)
    }
}
