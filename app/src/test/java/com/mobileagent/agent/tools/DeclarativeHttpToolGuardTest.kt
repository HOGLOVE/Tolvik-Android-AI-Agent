package com.mobileagent.agent.tools

import com.mobileagent.model.PluginToolSpec
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 声明式插件工具的出站守卫：URL 由插件声明、参数可由模型填，必须在建连前拦掉本机/内网。
 *
 * 回归点：本类原先直接 `Request.Builder().url(url)`，而 `http_fetch` 与 JS 插件的
 * `host.http` 都过了 `checkOutboundHost`，只有这里漏了。
 */
class DeclarativeHttpToolGuardTest {

    private fun tool(url: String) = DeclarativeHttpTool(
        pluginId = "p1",
        spec = PluginToolSpec(name = "probe", method = "GET", url = url),
        http = OkHttpClient()
    )

    private fun invoke(tool: DeclarativeHttpTool, args: JsonObject = JsonObject(emptyMap())) =
        runBlocking { tool.invoke(args) }

    @Test
    fun `本机地址被拦截`() {
        val result = invoke(tool("http://127.0.0.1:8080/admin"))
        assertTrue(result.isError)
        assertTrue(result.text.contains("禁止访问"))
    }

    @Test
    fun `内网地址被拦截`() {
        assertTrue(invoke(tool("http://192.168.1.1/status")).isError)
    }

    @Test
    fun `参数替换后变成内网也被拦截`() {
        val spec = PluginToolSpec(name = "probe", method = "GET", url = "http://{host}/api")
        val guarded = DeclarativeHttpTool("p1", spec, OkHttpClient())
        val result = invoke(guarded, buildJsonObject { put("host", JsonPrimitive("localhost")) })
        assertTrue(result.isError)
    }

    @Test
    fun `非 http 协议被拦截`() {
        assertTrue(invoke(tool("file:///etc/passwd")).isError)
    }

    @Test
    fun `十六进制与数字形式的环回地址也被拦截`() {
        // OkHttp 会把 0x7f.1 解析成 127.0.0.1，守卫必须在建连前就判掉
        assertTrue(invoke(tool("http://0x7f.1/admin")).isError)
        assertTrue(invoke(tool("http://2130706433/admin")).isError)
    }
}
