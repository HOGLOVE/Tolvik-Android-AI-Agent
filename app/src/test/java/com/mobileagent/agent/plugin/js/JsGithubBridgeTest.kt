package com.mobileagent.agent.plugin.js

import org.junit.Assert.assertEquals
import org.junit.Test

class JsGithubBridgeTest {

    private class GithubBridge : HostBridge {
        var lastCall: List<String>? = null

        override fun log(message: String) {}
        override fun kvGet(key: String): String? = null
        override fun kvSet(key: String, value: String) {}
        override fun kvDel(key: String) {}
        override fun workspaceList(path: String): String = ""
        override fun workspaceRead(path: String): String = ""
        override fun workspaceWrite(path: String, content: String): String = "ok"
        override fun http(method: String, url: String, headers: String, body: String): String = ""

        override fun github(pathOrUrl: String, method: String, headersJson: String, body: String): String {
            lastCall = listOf(pathOrUrl, method, headersJson, body)
            return """{"status":200,"headers":{},"body":"ok"}"""
        }
    }

    @Test
    fun hostGithubIsExposedAndForwardsArguments() {
        val bridge = GithubBridge()
        val script = """
            function tools() {
              return [{
                name: "whoami",
                description: "读取当前登录的 GitHub 帐号",
                parameters: { type: "object", properties: {} },
                invoke: function () {
                  return host.github("/user", "GET", "", "");
                }
              }];
            }
        """.trimIndent()

        val tools = JsRuntime.tools(JsRuntime.load(script, bridge)!!)

        assertEquals("""{"status":200,"headers":{},"body":"ok"}""", JsRuntime.invoke(tools[0], "{}"))
        assertEquals(listOf("/user", "GET", "", ""), bridge.lastCall)
    }
}
