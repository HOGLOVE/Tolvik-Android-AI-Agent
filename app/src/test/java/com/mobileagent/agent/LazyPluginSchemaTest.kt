package com.mobileagent.agent

import com.mobileagent.model.AppSettings
import com.mobileagent.model.PerfMode
import com.mobileagent.model.ToolPermission
import com.mobileagent.model.ToolResult
import kotlinx.coroutines.sync.Semaphore
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D 项接线验收：`AppSettings.lazyPluginSchemas` 开关经 [ToolExecutionEngine.toolSchemas]
 * 传导到 [ToolSchemaGroups.filterByGroups]，使 deep/demo 插件工具默认不进固定段。
 */
class LazyPluginSchemaTest {

    private class NamedTool(override val name: String) : AgentTool {
        override val description = "测试工具 $name"
        override val isReadOnly = true
        override fun properties(): JsonObject = buildJsonObject {}
        override suspend fun invoke(args: JsonObject): ToolResult = ToolResult.ok("ok")
    }

    private val tools = listOf(
        NamedTool("run_shell"),              // core 之外的 shell 组，用于验证非懒组不受影响
        NamedTool("read_file"),              // core
        NamedTool("plg_deep_search_code"),   // 懒加载组
        NamedTool("plg_demo_ping")           // 懒加载组
    )

    private fun engine() = ToolExecutionEngine(
        toolRegistry = ToolRegistry { listOf(BuiltinToolSource(tools)) },
        toolCallDao = InMemoryChatStore().toolCallDao,
        messageDao = InMemoryChatStore().messageDao,
        clock = { 1_000L },
        browserSiteAllowed = { false },
        parallelGate = Semaphore(4),
        database = null
    )

    private fun settings(lazy: Boolean) = AppSettings(
        enabledTools = tools.map { it.name }.toSet(),
        toolPermission = ToolPermission.ALLOW,
        perfMode = PerfMode.FAST,
        lazyPluginSchemas = lazy
    )

    private fun names(lazy: Boolean) = engine().toolSchemas(settings(lazy))
        .mapNotNull { it.function?.name }.toSet()

    @Test
    fun `开关关闭时 deep demo 工具照常全量下发（向后兼容）`() {
        val present = names(lazy = false)
        assertTrue("run_shell 应在", "run_shell" in present)
        assertTrue("plg_deep_search_code 应在", "plg_deep_search_code" in present)
        assertTrue("plg_demo_ping 应在", "plg_demo_ping" in present)
        assertEquals(4, present.size)
    }

    @Test
    fun `开关开启时 deep demo 工具不注入固定段`() {
        val present = names(lazy = true)
        assertTrue("core 工具 read_file 应保留", "read_file" in present)
        assertTrue("非懒组 shell 应保留", "run_shell" in present)
        assertFalse("plg_deep_search_code 应被过滤", "plg_deep_search_code" in present)
        assertFalse("plg_demo_ping 应被过滤", "plg_demo_ping" in present)
    }

    @Test
    fun `开关开启后预算口径随 schema 一起收窄`() {
        val before = engine().toolSchemas(settings(lazy = false))
        val after = engine().toolSchemas(settings(lazy = true))
        val charsBefore = toolSchemaChars(before)
        val charsAfter = toolSchemaChars(after)
        assertTrue("开启懒加载后 schema 字符数应下降：$charsAfter >= $charsBefore", charsAfter < charsBefore)
    }

    @Test
    fun `开关开启时本会话用过的 deep 工具被按需激活注入`() {
        val eng = engine()
        val cfg = settings(lazy = true)
        // 未激活：deep/demo 都不注入
        val cold = eng.toolSchemas(cfg).mapNotNull { it.function?.name }.toSet()
        assertFalse("冷启动 deep 不注入", "plg_deep_search_code" in cold)

        // 会话里用过 deep 工具 → 激活 deep 组，deep 恢复注入，demo 仍不注入
        val active = ToolSchemaGroups.activeLazyGroupsFrom(listOf("plg_deep_search_code"))
        val warm = eng.toolSchemas(cfg, activeLazyGroups = active).mapNotNull { it.function?.name }.toSet()
        assertTrue("已用 deep 工具应恢复注入", "plg_deep_search_code" in warm)
        assertFalse("未用的 demo 工具仍不注入", "plg_demo_ping" in warm)
        assertTrue("core 工具始终保留", "read_file" in warm)
    }
}
