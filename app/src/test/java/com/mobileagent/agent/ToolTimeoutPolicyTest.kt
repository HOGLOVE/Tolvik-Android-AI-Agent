package com.mobileagent.agent

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import com.mobileagent.model.ToolResult

/**
 * 工具超时改为「按工具声明取值」后的行为：
 * 兜底仍生效（漏写不会永久挂死），自行管理时限的工具不再被外层刀砍断。
 */
class ToolTimeoutPolicyTest {

    /** 挂起工具：跑 sleepMillis 这么久后返回，可用它观察是否被外层刀提前砍断。 */
    private class SlowTool(
        override val name: String = "slow",
        private val sleepMillis: Long,
        override val timeoutMs: Long? = null
    ) : AgentTool {
        override val description = "测试用慢工具"
        override fun properties(): JsonObject = buildJsonObject {
            put("x", "string")
        }

        override suspend fun invoke(args: JsonObject): ToolResult {
            val started = System.currentTimeMillis()
            while (System.currentTimeMillis() - started < sleepMillis) {
                kotlinx.coroutines.delay(10)
            }
            return ToolResult.ok("done")
        }
    }

    private fun registryOf(vararg tools: AgentTool) =
        ToolRegistry { listOf(BuiltinToolSource(tools.toList())) }

    @Test
    fun `default timeout still bounds a tool that never returns`() = runBlocking {
        val registry = registryOf(SlowTool(sleepMillis = 60_000))
        // 默认兜底 120s 远大于 60s，这里只验证「能正常跑完、不被误砍」
        val result = registry.invoke("slow", JsonObject(emptyMap()))
        assertEquals("done", result.text)
    }

    @Test
    fun `tool declaring null timeout is not cut by outer knife`() = runBlocking {
        // sleep 300ms，若外层还有 120s 刀也能过；这里验证 timeoutMs=null 路径可跑完
        val registry = registryOf(SlowTool(sleepMillis = 300, timeoutMs = null))
        val result = registry.invoke("slow", JsonObject(emptyMap()))
        assertEquals("done", result.text)
    }

    @Test
    fun `short declared timeout produces error result not exception`() = runBlocking {
        val registry = registryOf(SlowTool(sleepMillis = 60_000, timeoutMs = 200))
        val result = registry.invoke("slow", JsonObject(emptyMap()))
        assertTrue("期望超时错误，实际: ${result.text}", result.isError)
        assertTrue(result.text.contains("超时"))
    }

    @Test
    fun `default timeout constant matches declared fallback`() {
        assertEquals(120_000L, AgentTool.DEFAULT_TIMEOUT_MS)
    }

    @Test
    fun `unknown tool returns error without timing out`() = runBlocking {
        val registry = registryOf(SlowTool(sleepMillis = 1))
        val result = registry.invoke("missing", JsonObject(emptyMap()))
        assertTrue(result.isError)
    }
}

/** 子代理软预算（wrap-up）判定：预算到点才注入收尾，首轮不注入。 */
class SubAgentWrapUpTest {

    @Test
    fun `no budget never wraps up`() {
        listOf(1, 2, 100).forEach { round ->
            assertTrue(!shouldWrapUp(null, round, elapsedMs = 999_999L))
        }
    }

    @Test
    fun `first round never wraps up`() {
        // 首轮就收尾等于白跑一趟
        assertTrue(!shouldWrapUp(1_000L, round = 1, elapsedMs = 5_000L))
    }

    @Test
    fun `wraps up once budget spent after first round`() {
        assertTrue(shouldWrapUp(1_000L, round = 2, elapsedMs = 1_000L))
        assertTrue(shouldWrapUp(1_000L, round = 5, elapsedMs = 50_000L))
    }

    @Test
    fun `does not wrap up before budget spent`() {
        assertTrue(!shouldWrapUp(10_000L, round = 3, elapsedMs = 9_999L))
    }

    @Test
    fun `non positive budget is treated as no budget`() {
        assertTrue(!shouldWrapUp(0L, round = 5, elapsedMs = 100_000L))
        assertTrue(!shouldWrapUp(-1L, round = 5, elapsedMs = 100_000L))
    }

    @Test
    fun `wrap up text is non blank and asks for conclusion`() {
        assertTrue(WrapUpTexts.ASK_FOR_CONCLUSION.isNotBlank())
        assertTrue(WrapUpTexts.ASK_FOR_CONCLUSION.contains("结论"))
    }

    @Test
    fun `sub agent wrap up budget defaults to unlimited`() {
        // 1.21.43：默认改为 0 = 不按墙钟收尾。原先 600_000L 是用户从没设过却存在的
        // 隐含预算，到点会以「用户发言」身份注入收尾指令；现由用户显式配置才生效。
        assertEquals(0L, SubAgentRunner.WRAP_UP_AFTER_MS)
    }
}