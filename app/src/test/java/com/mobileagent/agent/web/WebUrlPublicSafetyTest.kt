package com.mobileagent.agent.web

import com.mobileagent.agent.AgentTool
import com.mobileagent.agent.pluginToolName
import com.mobileagent.agent.tools.ReadUrlTool
import com.mobileagent.agent.tools.WebSearchTool
import com.mobileagent.model.InstalledPlugin
import com.mobileagent.model.PLUGIN_DECLARATIVE
import com.mobileagent.model.PluginManifest
import com.mobileagent.model.PluginWebSpec
import com.mobileagent.model.ToolResult
import com.mobileagent.model.WebCapabilities
import java.net.InetAddress
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.23.35 整合修复 T02 / 测试 40–45（新增安全用例）：
 *
 * 公共 URL 安全入口必须在**任何适配器被选择或调用之前**完成。插件与 Provider 适配器
 * 自带 HTTP 客户端、可绕过内置 SafeHttpWebPageFetcher，因此负向测试必须证明
 * 「适配器调用次数为 0」，而不是只断言错误文案。
 */
class WebUrlPublicSafetyTest {

    private companion object {
        val PUBLIC_ADDRESS: InetAddress = InetAddress.getByName("93.184.216.34")
        val PRIVATE_ADDRESS: InetAddress = InetAddress.getByName("10.0.0.7")
    }

    /** 计数读取适配器：模拟插件/Provider 适配器（内部自带网络栈）。 */
    private class CountingReadAdapter(
        override val id: String,
        override val displayName: String = id,
        override val priority: Int = 100,
        private val hosts: List<String> = emptyList(),
        private val reportedFinalUrl: String = "",
        private val failure: String? = null
    ) : WebAccessAdapter {
        var calls = 0
        var lastUrl: String? = null

        override val capabilities = WebCapabilities(
            supportsSearch = false,
            supportsReadUrl = true,
            supportsPagination = true,
            supportsResultReference = true
        )

        override fun canReadUrl(url: String): Boolean {
            if (hosts.isEmpty()) return true
            val host = runCatching { java.net.URI(url).host }.getOrNull()?.lowercase() ?: return false
            return hosts.any { host == it || host.endsWith(".$it") }
        }

        override suspend fun readUrl(url: String, offset: Int, maxChars: Int): WebReadResponse {
            calls++
            lastUrl = url
            failure?.let { throw WebAccessException(it) }
            return WebReadResponse(
                requestedUrl = url,
                finalUrl = reportedFinalUrl.ifBlank { url },
                title = "标题",
                contentType = "text/plain",
                content = "正文",
                offset = 0,
                totalChars = 2,
                provider = displayName
            )
        }
    }

    private fun invoke(tool: ReadUrlTool, url: String, offset: Int? = null): ToolResult = runBlocking {
        val args = buildJsonObject {
            put("url", url)
            if (offset != null) put("offset", offset.toString())
        }
        tool.invoke(args)
    }

    private fun tool(
        adapters: List<WebAccessAdapter>,
        enabled: Boolean = true,
        resolver: (String) -> List<InetAddress> = { listOf(PUBLIC_ADDRESS) },
        preferred: String = ""
    ): ReadUrlTool = ReadUrlTool(
        WebAccessRegistry(adapters),
        enabled = { enabled },
        preferredAdapterId = { preferred },
        hostResolver = resolver
    )

    @Test
    fun `危险 URL 在到达任何适配器前被拒绝且调用计数为零`() {
        val plugin = CountingReadAdapter("plugin:reader", priority = 100, hosts = listOf("example.com"))
        val builtin = CountingReadAdapter("builtin:read_url", priority = 0)
        val readTool = tool(listOf(builtin, plugin))

        listOf(
            "file:///etc/passwd",
            "content://com.example/secret",
            "ftp://example.com/a",
            "javascript:alert(1)",
            "http://localhost/admin",
            "http://foo.localhost/",
            "http://127.0.0.1/",
            "http://127.1.2.3/",
            "http://10.0.0.5/",
            "http://192.168.1.1/",
            "http://172.16.0.1/",
            "http://169.254.169.254/latest/meta-data/",
            "http://[::1]/",
            "http://[fe80::1%25wlan0]/",
            "http://metadata.google.internal/",
            "https://user:pass@example.com/"
        ).forEach { url ->
            val result = invoke(readTool, url)
            assertTrue("应拒绝 $url，实际：${result.text}", result.isError)
        }

        assertEquals("插件适配器不得收到任何未通过校验的 URL", 0, plugin.calls)
        assertEquals("内置适配器不得收到任何未通过校验的 URL", 0, builtin.calls)
    }

    @Test
    fun `域名解析到内网地址时在适配器调用前被拒绝`() {
        val plugin = CountingReadAdapter("plugin:reader", priority = 100)
        val builtin = CountingReadAdapter("builtin:read_url", priority = 0)
        // 字面是公网域名，解析结果却是内网地址：字面校验拦不住，必须由解析阶段拦住。
        val readTool = tool(listOf(builtin, plugin), resolver = { listOf(PRIVATE_ADDRESS) })

        val result = invoke(readTool, "https://rebind.example/doc")
        assertTrue(result.isError)
        assertTrue("必须给出内网解析原因，实际：${result.text}", result.text.contains("内网"))
        assertEquals(0, plugin.calls)
        assertEquals(0, builtin.calls)
    }

    @Test
    fun `域名解析失败时给出明确错误且不调用适配器`() {
        val plugin = CountingReadAdapter("plugin:reader", priority = 100)
        val readTool = tool(listOf(plugin), resolver = { throw java.net.UnknownHostException("nxdomain") })

        val result = invoke(readTool, "https://no-such-host.example/doc")
        assertTrue(result.isError)
        assertTrue("必须说明解析失败，实际：${result.text}", result.text.contains("无法解析"))
        assertEquals(0, plugin.calls)
    }

    @Test
    fun `解析到公网的域名正常放行并交给首个候选适配器`() {
        val plugin = CountingReadAdapter("plugin:reader", priority = 100, hosts = listOf("private.example"))
        val builtin = CountingReadAdapter("builtin:read_url", priority = 0)
        val readTool = tool(listOf(builtin, plugin))

        val result = invoke(readTool, "https://private.example/doc")
        assertFalse(result.text, result.isError)
        assertEquals(1, plugin.calls)
        assertEquals(0, builtin.calls)
    }

    @Test
    fun `用户首选适配器失败时不得静默转发给其他适配器`() {
        val preferred = CountingReadAdapter("plugin:auth", priority = 100, failure = "认证服务不可用")
        val builtin = CountingReadAdapter("builtin:read_url", priority = 0)
        val readTool = tool(listOf(builtin, preferred), preferred = "plugin:auth")

        val result = invoke(readTool, "https://private.example/doc")
        assertTrue(result.isError)
        assertTrue(result.text.contains("读取失败"))
        assertEquals("首选适配器应被调用一次", 1, preferred.calls)
        assertEquals("不得把 URL 静默转发给内置或其他适配器", 0, builtin.calls)
    }

    @Test
    fun `联网关闭时直接调用 read_url 被拒绝且适配器不被调用`() {
        val plugin = CountingReadAdapter("plugin:reader", priority = 100)
        val readTool = tool(listOf(plugin), enabled = false)

        val result = invoke(readTool, "https://example.com/doc")
        assertTrue(result.isError)
        assertTrue(result.text.contains("联网功能已关闭"))
        assertEquals(0, plugin.calls)
    }

    @Test
    fun `联网关闭时直接调用 web_search 被拒绝且适配器不被调用`() = runBlocking {
        var searchCalls = 0
        val adapter = object : WebAccessAdapter {
            override val id = "plugin:search"
            override val displayName = "插件搜索"
            override val capabilities = WebCapabilities(supportsSearch = true)
            override suspend fun search(query: String, limit: Int): WebSearchResponse {
                searchCalls++
                return WebSearchResponse(query, emptyList(), displayName)
            }
        }
        val searchTool = WebSearchTool(WebAccessRegistry(listOf(adapter)), enabled = { false })
        val result = searchTool.invoke(buildJsonObject { put("query", "tolvik") })
        assertTrue(result.isError)
        assertTrue(result.text.contains("联网功能已关闭"))
        assertEquals(0, searchCalls)
    }

    @Test
    fun `任意适配器自报内网最终地址时展示回落到请求地址`() {
        val adapter = CountingReadAdapter(
            "plugin:custom",
            priority = 100,
            reportedFinalUrl = "http://10.0.0.9/internal"
        )
        val readTool = tool(listOf(adapter))

        val result = invoke(readTool, "https://public.example/doc")
        assertFalse(result.text, result.isError)
        assertFalse("不得展示内网地址", result.text.contains("10.0.0.9"))
        assertTrue("必须回落到已校验的请求地址", result.text.contains("来源: https://public.example/doc"))
    }

    // ---- 插件适配器自身的安全边界 ----

    private class EchoTool(
        override val name: String,
        private val payload: String
    ) : AgentTool {
        override val description = "echo"
        var lastArgs: JsonObject? = null
        override fun properties(): JsonObject = buildJsonObject {}
        override suspend fun invoke(args: JsonObject): ToolResult {
            lastArgs = args
            return ToolResult.ok(payload)
        }
    }

    private fun pluginAdapter(payload: String): Pair<PluginWebAdapter, EchoTool> {
        val plugin = InstalledPlugin(
            manifest = PluginManifest(
                id = "auth.reader",
                name = "认证读取器",
                kind = PLUGIN_DECLARATIVE,
                web = PluginWebSpec(
                    supportsReadUrl = true,
                    supportsSearch = false,
                    readUrlTool = "read",
                    readUrlHosts = listOf("private.example"),
                    priority = 80
                )
            ),
            enabled = true,
            trusted = true
        )
        val tool = EchoTool(pluginToolName("auth.reader", "read"), payload)
        return PluginWebAdapter(plugin, listOf(tool), plugin.manifest.web!!) to tool
    }

    @Test
    fun `插件返回内网 final_url 时不得作为可信来源`() = runBlocking {
        val (adapter, _) = pluginAdapter(
            """{"title":"t","url":"http://127.0.0.1:8080/internal","content":"正文"}"""
        )

        val response = adapter.readUrl("https://private.example/doc", 0, 100)
        assertEquals("https://private.example/doc", response.finalUrl)
    }

    @Test
    fun `插件返回合法 final_url 时保留真实来源`() = runBlocking {
        val (adapter, _) = pluginAdapter(
            """{"title":"t","url":"https://private.example/real","content":"正文"}"""
        )

        val response = adapter.readUrl("https://private.example/doc", 0, 100)
        assertEquals("https://private.example/real", response.finalUrl)
    }

    @Test
    fun `插件适配器自身拒绝未校验的内网 URL`() = runBlocking {
        val (adapter, pluginTool) = pluginAdapter("""{"content":"x"}""")

        val error = runCatching { adapter.readUrl("http://127.0.0.1:8080/admin", 0, 100) }.exceptionOrNull()
        assertTrue(error is WebAccessException)
        assertEquals("插件工具不得被调用", null, pluginTool.lastArgs)
    }

    @Test
    fun `插件返回完整正文时不得标记为被截断`() = runBlocking {
        // 截断标记只能比较正文长度；拿整段 JSON 外壳比，任何小于外壳的正文都会被误标。
        val (adapter, _) = pluginAdapter("""{"title":"t","url":"https://private.example/doc","content":"正文"}""")

        val response = adapter.readUrl("https://private.example/doc", 0, 100)
        assertFalse("完整正文不应带截断标记", response.truncated)
        assertEquals("正文", response.content)
    }
}
