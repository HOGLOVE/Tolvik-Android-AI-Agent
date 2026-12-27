package com.mobileagent.agent.tools

import com.mobileagent.agent.web.SafeDns
import com.mobileagent.model.PluginToolSpec
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R-06：三条「目标地址由模型/插件决定」的路径必须在**建连解析**阶段再过一道闸门。
 *
 * 入口的 [checkOutboundHost] 只做字面校验，域名解析到内网仍能通过；把 [SafeDns] 挂到
 * OkHttpClient 上后，真正建连用的那份解析结果就是被校验过的，DNS 重绑定窗口随之关闭。
 */
class OutboundDnsGuardTest {

    @Test
    fun `http_fetch 建连使用安全 DNS`() {
        val tool = HttpFetchTool(cleartextHosts = { emptyList() })
        assertTrue("http_fetch 的客户端必须挂 SafeDns", tool.client.dns is SafeDns)
    }

    @Test
    fun `声明式插件 HTTP 建连使用安全 DNS`() {
        val tool = DeclarativeHttpTool(
            pluginId = "demo",
            spec = PluginToolSpec(
                name = "fetch",
                method = "GET",
                url = "https://example.com/api"
            ),
            cleartextHosts = { emptyList() }
        )
        assertTrue("声明式插件工具的客户端必须挂 SafeDns", tool.guarded.dns is SafeDns)
    }
}
