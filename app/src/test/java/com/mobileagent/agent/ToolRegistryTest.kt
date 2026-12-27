package com.mobileagent.agent

import com.mobileagent.model.ToolResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException

/**
 * ToolRegistry.invoke 的兜底契约：
 * 来源装载（sourcesProvider）与工具实现抛出的异常必须降级为错误 ToolResult，
 * 不允许击穿注册表——否则异常会绕过请求层的人话转换，UI 只剩兜底文案「运行失败」。
 */
class ToolRegistryTest {

    private fun stubTool(
        name: String,
        result: ToolResult,
        timeoutMs: Long? = 1_000L
    ): AgentTool = object : AgentTool {
        override val name = name
        override val description = "测试工具"
        override val timeoutMs = timeoutMs
        override fun properties(): JsonObject = buildJsonObject { }
        override suspend fun invoke(args: JsonObject): ToolResult = result
    }

    @Test
    fun `来源装载抛异常时降级为错误结果`() = runTest {
        val registry = ToolRegistry(sourcesProvider = { error("来源装载失败") })
        val result = registry.invoke("any_tool", buildJsonObject { })
        assertTrue(result.isError)
        assertTrue(result.text.contains("来源装载失败"))
    }

    @Test
    fun `来源装载抛无消息异常时回退为类名`() = runTest {
        val registry = ToolRegistry(sourcesProvider = { throw EOFException() })
        val result = registry.invoke("any_tool", buildJsonObject { })
        assertTrue(result.isError)
        assertTrue(result.text.contains("EOFException"))
    }

    @Test
    fun `未注册工具返回错误结果`() = runTest {
        val registry = ToolRegistry(sourcesProvider = { emptyList() })
        val result = registry.invoke("nope", buildJsonObject { })
        assertTrue(result.isError)
        assertTrue(result.text.contains("未注册的工具"))
    }

    @Test
    fun `工具实现抛无消息异常时回退为类名`() = runTest {
        // message == null 的异常（如 okio 流被服务端掐断时的 EOFException）曾是一句
        // 「运行失败」的直接来源；注册表必须兜住并保留可定位的类名。
        val boom = object : AgentTool {
            override val name = "boom"
            override val description = "测试工具"
            override val timeoutMs = 1_000L
            override fun properties(): JsonObject = buildJsonObject { }
            override suspend fun invoke(args: JsonObject): ToolResult = throw EOFException()
        }
        val registry = ToolRegistry(sourcesProvider = { listOf(BuiltinToolSource(listOf(boom))) })
        val result = registry.invoke("boom", buildJsonObject { })
        assertTrue(result.isError)
        assertTrue(result.text.contains("执行失败"))
        assertTrue(result.text.contains("EOFException"))
    }

    @Test
    fun `正常工具结果原样返回`() = runTest {
        val ok = stubTool("ok_tool", ToolResult.ok("完成"))
        val registry = ToolRegistry(sourcesProvider = { listOf(BuiltinToolSource(listOf(ok))) })
        val result = registry.invoke("ok_tool", buildJsonObject { })
        assertTrue(!result.isError)
        assertTrue(result.text.contains("完成"))
    }

    private fun registryOf(tool: AgentTool) = ToolRegistry(sourcesProvider = {
        listOf(BuiltinToolSource(listOf(tool)))
    })

    @Test
    fun `工具抛异常时结果为错误态而非空内容`() = runTest {
        val boom = object : AgentTool {
            override val name = "boom2"
            override val description = "测试工具"
            override val timeoutMs: Long? = 1_000L
            override fun properties(): JsonObject = buildJsonObject { }
            override suspend fun invoke(args: JsonObject): ToolResult = throw IllegalStateException("沙箱不可用")
        }
        val result = registryOf(boom).invoke("boom2", buildJsonObject { })
        assertTrue(result.isError)
        assertTrue("错因必须可见：${result.text}", result.text.contains("沙箱不可用"))
        assertTrue(result.text.isNotBlank())
    }

    @Test
    fun `工具返回空串时转为 EMPTY_RESULT 错误态`() = runTest {
        val result = registryOf(stubTool("silent", ToolResult.ok(""))).invoke("silent", buildJsonObject { })
        assertTrue("空内容且无错误不能当作成功", result.isError)
        assertTrue(result.text.startsWith(EMPTY_RESULT_CODE))
        assertTrue(result.text.contains("silent"))
    }

    @Test
    fun `工具返回纯空白时同样转为错误态`() = runTest {
        val result = registryOf(stubTool("blank", ToolResult.ok("  \n\t "))).invoke("blank", buildJsonObject { })
        assertTrue(result.isError)
        assertTrue(result.text.startsWith(EMPTY_RESULT_CODE))
    }

    @Test
    fun `失败但没写原因时补上可读原因`() = runTest {
        val result = registryOf(stubTool("noreason", ToolResult.error(""))).invoke("noreason", buildJsonObject { })
        assertTrue(result.isError)
        assertTrue(result.text.startsWith(EMPTY_RESULT_CODE))
    }

    @Test
    fun `有内容的成功结果原样返回`() = runTest {
        val ok = ToolResult.ok("exit=0\nhello")
        val result = registryOf(stubTool("fine", ok)).invoke("fine", buildJsonObject { })
        assertTrue(!result.isError)
        assertTrue(result.text == "exit=0\nhello")
    }

    /** 参数级确认判断可覆写的工具桩。 */
    private fun confirmTool(
        name: String,
        onConfirm: suspend (JsonObject) -> Boolean
    ): AgentTool = object : AgentTool {
        override val name = name
        override val description = "测试工具"
        override fun properties(): JsonObject = buildJsonObject { }
        override suspend fun invoke(args: JsonObject): ToolResult = ToolResult.ok("ok")
        override suspend fun needsConfirmation(args: JsonObject): Boolean = onConfirm(args)
    }

    @Test
    fun `needsConfirmation 抛普通异常时按需要确认处理`() = runTest {
        // Fail-Closed：判断逻辑崩溃的敏感工具不能在全局 ALLOW 下静默放行。
        val boom = confirmTool("fragile") { error("判断逻辑崩溃") }
        val registry = ToolRegistry(sourcesProvider = { listOf(BuiltinToolSource(listOf(boom))) })
        assertTrue(registry.needsConfirmation("fragile", buildJsonObject { }))
    }

    @Test
    fun `needsConfirmation 抛 CancellationException 时原样透传`() = runTest {
        // 取消不能被降级成「需要确认」吞掉，否则上层停止/超时意图丢失。
        val cancelled = confirmTool("cancelled") { throw CancellationException("stop") }
        val registry = ToolRegistry(sourcesProvider = { listOf(BuiltinToolSource(listOf(cancelled))) })
        val thrown = runCatching { registry.needsConfirmation("cancelled", buildJsonObject { }) }
            .exceptionOrNull()
        assertTrue("应原样透传 CancellationException，实际=$thrown", thrown is CancellationException)
    }

    @Test
    fun `needsConfirmation 正常返回值不被改写`() = runTest {
        val yes = confirmTool("yes") { true }
        val no = confirmTool("no") { false }
        val registry = ToolRegistry(sourcesProvider = { listOf(BuiltinToolSource(listOf(yes, no))) })
        assertTrue(registry.needsConfirmation("yes", buildJsonObject { }))
        assertFalse(registry.needsConfirmation("no", buildJsonObject { }))
    }
}
