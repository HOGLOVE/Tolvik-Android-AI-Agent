package com.mobileagent.agent

import kotlinx.coroutines.CancellationException
import com.mobileagent.util.humanizeError
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.mobileagent.model.ToolResult

/** 工具执行的统一超时兜底（B2②）与错误信息翻译（B8）。 */
class ToolExecutionGuardTest {

    /** 永不返回的工具：只有统一超时能把它救回来。 */
    private class HangingTool(
        override val name: String = "hang",
        private val millis: Long = Long.MAX_VALUE
    ) : AgentTool {
        override val description = "test"
        override val requiredArgs = listOf<String>()
        override fun properties(): JsonObject = buildJsonObject {}
        override suspend fun invoke(args: JsonObject): ToolResult {
            delay(millis)
            return ToolResult.ok("不该走到这里")
        }
    }

    private class BoomTool : AgentTool {
        override val name = "boom"
        override val description = "test"
        override val requiredArgs = listOf<String>()
        override fun properties(): JsonObject = buildJsonObject {}
        override suspend fun invoke(args: JsonObject): ToolResult = error("内部炸了")
    }

    private fun registryOf(vararg tools: AgentTool) =
        ToolRegistry { listOf(BuiltinToolSource(tools.toList())) }

    @Test
    fun `永不返回的工具被统一超时中止`() = runTest {
        val registry = registryOf(HangingTool())
        val result = registry.invoke("hang", buildJsonObject {})
        assertTrue("应判为错误", result.isError)
        assertTrue("文案要点明超时：${result.text}", result.text.contains("超时"))
        assertTrue("文案要提示死循环排查：${result.text}", result.text.contains("死循环"))
    }

    @Test
    fun `普通异常仍走原路径不误判为超时`() = runTest {
        val result = registryOf(BoomTool()).invoke("boom", buildJsonObject {})
        assertTrue(result.isError)
        assertTrue("实际：${result.text}", result.text.contains("执行失败"))
        assertFalse(result.text.contains("超时"))
    }

    @Test
    fun `主动取消不能被降级成工具错误`() = runTest {
        val registry = registryOf(
            object : AgentTool {
                override val name = "cancel"
                override val description = "test"
                override fun properties(): JsonObject = buildJsonObject {}
                override suspend fun invoke(args: JsonObject): ToolResult =
                    throw CancellationException("stopped")
            }
        )
        var thrown = false
        try {
            registry.invoke("cancel", buildJsonObject {})
        } catch (e: CancellationException) {
            thrown = true
        }
        assertTrue("取消必须原样抛出，否则上层会当成工具失败继续流程", thrown)
    }

    @Test
    fun `未注册的工具仍然报错`() = runTest {
        val result = registryOf(BoomTool()).invoke("nope", buildJsonObject {})
        assertTrue(result.isError)
        assertTrue(result.text.contains("未注册"))
    }

    // ---- B8：错误信息翻译 ----

    private fun humanize(message: String): String = humanizeError(java.io.IOException(message))

    @Test
    fun `401 与 403 翻译成鉴权失败且不回显响应体`() {
        val body = """{"error":{"message":"Incorrect API key provided: sk-abc***xyz"}}"""
        for (code in listOf("401", "403")) {
            val text = humanize("HTTP $code: $body")
            assertTrue("$code 应提示鉴权：$text", text.contains("鉴权失败"))
            assertTrue("$code 不能泄露 key 片段：$text", !text.contains("sk-abc"))
        }
    }

    @Test
    fun `404 与 429 各自给出可操作提示`() {
        assertTrue(humanize("HTTP 404: {}").contains("Base URL"))
        val rate = humanize("HTTP 429: {}")
        assertTrue(rate.contains("额度") || rate.contains("频繁"))
    }

    @Test
    fun `400 与 5xx 分别归类`() {
        assertTrue(humanize("HTTP 400: {}").contains("400"))
        assertTrue(humanize("HTTP 503: {}").contains("服务端"))
    }

    @Test
    fun `未知错误只取第一行并砍掉 JSON 噪音`() {
        val text = humanize("""Unexpected token: {"detail":"internal stack..."}""")
        assertFalse("不应带出 JSON：$text", text.contains("internal stack"))
        assertTrue(text.isNotBlank())
    }

    @Test
    fun `无消息的异常仍给得出文案`() {
        assertTrue(humanize("").isNotBlank())
    }

    @Test
    fun `网络异常保持原有翻译`() {
        assertTrue(humanizeError(java.net.UnknownHostException("dns")).contains("Base URL"))
        assertTrue(humanizeError(java.net.SocketTimeoutException("t")).contains("超时"))
    }

    // ---- B6：退避时长 ----

    @Test
    fun `退避时长指数增长`() {
        val base = 600L
        val jitter = 0L
        assertEquals(base, retryDelayMs(1, base, jitter))
        assertEquals(base * 2, retryDelayMs(2, base, jitter))
        assertEquals(base * 4, retryDelayMs(3, base, jitter))
    }

    @Test
    fun `退避抖动落在上限内且非负`() {
        repeat(50) {
            val d = retryDelayMs(2)
            assertTrue("实际 $d", d in 1200L..1500L)
        }
        assertTrue(retryDelayMs(1) in 600L..900L)
    }

    @Test
    fun `异常大的重试次数不会溢出`() {
        assertTrue(retryDelayMs(64) > 0)
        assertTrue(retryDelayMs(0) > 0)
    }
}
