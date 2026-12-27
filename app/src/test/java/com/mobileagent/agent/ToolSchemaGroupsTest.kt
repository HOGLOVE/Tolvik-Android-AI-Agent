package com.mobileagent.agent

import com.mobileagent.net.WireFunctionSpec
import com.mobileagent.net.WireTool
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolSchemaGroupsTest {

    @Test
    fun deviceToolMapsToDeviceGroup() {
        assertEquals(ToolSchemaGroups.GROUP_DEVICE, ToolSchemaGroups.groupOf("device"))
        assertEquals(ToolSchemaGroups.GROUP_DEVICE, ToolSchemaGroups.groupOf("device_location"))
    }

    @Test
    fun deepAndDemoPluginToolsMapToTheirOwnLazyGroups() {
        assertEquals(ToolSchemaGroups.GROUP_PLUGIN_DEEP, ToolSchemaGroups.groupOf("plg_deep_search_code"))
        assertEquals(ToolSchemaGroups.GROUP_PLUGIN_DEMO, ToolSchemaGroups.groupOf("plg_demo_weather_now"))
        assertTrue(ToolSchemaGroups.GROUP_PLUGIN_DEEP in ToolSchemaGroups.LAZY_GROUPS)
        assertTrue(ToolSchemaGroups.GROUP_PLUGIN_DEMO in ToolSchemaGroups.LAZY_GROUPS)
        // 其他插件工具仍落 core，不被误判为懒加载组
        assertEquals(ToolSchemaGroups.GROUP_CORE, ToolSchemaGroups.groupOf("plg_wb_wb_accounts"))
    }

    private fun tool(name: String): WireTool = WireTool(
        function = WireFunctionSpec(
            name = name,
            description = "desc-$name",
            parameters = Json.parseToJsonElement("""{"type":"object","properties":{"q":{"type":"string"}},"required":["q"]}""") as JsonObject
        )
    )

    @Test
    fun lazyGroupsAreExcludedUnlessExplicitlyAllowed() {
        val schemas = listOf(
            tool("run_shell"),            // core
            tool("plg_deep_search_code"), // deep (lazy)
            tool("plg_demo_weather_now"), // demo (lazy)
            tool("plg_wb_wb_accounts")    // core plugin
        )
        // 默认关：allowedGroups==null 且 lazyGroupsDefaultOff=true → 排除 deep/demo
        val off = ToolSchemaGroups.filterByGroups(schemas, null, lazyGroupsDefaultOff = true)
        assertEquals(listOf("run_shell", "plg_wb_wb_accounts"), off.map { it.function?.name })
        // 显式点名 deep 组 → 注入 deep + 永远保留的 core，demo 仍排除；shell 未被点名故不含
        val withDeep = ToolSchemaGroups.filterByGroups(
            schemas, setOf(ToolSchemaGroups.GROUP_PLUGIN_DEEP), lazyGroupsDefaultOff = true
        )
        assertEquals(
            listOf("plg_deep_search_code", "plg_wb_wb_accounts"),
            withDeep.map { it.function?.name }
        )
        // 旧语义：lazyGroupsDefaultOff=false 且 null → 全量保留（不误伤现状）
        val legacy = ToolSchemaGroups.filterByGroups(schemas, null)
        assertEquals(4, legacy.size)
    }

    @Test
    fun activeLazyGroupsAreInjectedButInactiveOnesStayOut() {
        val schemas = listOf(
            tool("run_shell"),            // shell（非懒组，始终保留）
            tool("plg_deep_search_code"), // deep (lazy)
            tool("plg_demo_weather_now"), // demo (lazy)
            tool("plg_wb_wb_accounts")    // core plugin
        )
        // 本会话只用过 deep 工具 → 只激活 deep 组
        val active = ToolSchemaGroups.activeLazyGroupsFrom(
            listOf("plg_deep_search_code", "plg_wb_wb_accounts")
        )
        assertEquals(setOf(ToolSchemaGroups.GROUP_PLUGIN_DEEP), active)
        val filtered = ToolSchemaGroups.filterByGroups(
            schemas, null, lazyGroupsDefaultOff = true, activeLazyGroups = active
        )
        assertEquals(
            listOf("run_shell", "plg_deep_search_code", "plg_wb_wb_accounts"),
            filtered.map { it.function?.name }
        )
        // 非插件/普通工具名不会被误判为懒组
        assertEquals(emptySet<String>(), ToolSchemaGroups.activeLazyGroupsFrom(listOf("run_shell", "device")))
    }

    @Test
    fun compactSchemaKeepsRequiredAndDropsProperties() {
        val compact = ToolSchemaGroups.compactSchema(tool("plg_deep_search_code"))
        val params = compact.function!!.parameters
        assertTrue(params["properties"] is JsonObject)
        assertEquals(0, (params["properties"] as JsonObject).size)
        assertEquals("q", (params["required"] as kotlinx.serialization.json.JsonArray)[0].jsonPrimitive.content)
        assertEquals("desc-plg_deep_search_code", compact.function!!.description)
        // 不修改入参
        assertEquals(1, (tool("plg_deep_search_code").function!!.parameters["properties"] as JsonObject).size)
    }

    @Test
    fun builtinLowFrequencyGroupsAreLazyAndActivatedBySessionIntent() {
        val schemas = listOf(
            tool("read_file"),
            tool("calendar_events"),
            tool("zip_dir"),
            tool("generate_video"),
            tool("ocr_image")
        )
        // 日常编码对话不激活任何低频内置组
        val codingActive = ToolSchemaGroups.activeLazyGroupsFrom(
            usedToolNames = emptyList(),
            userTexts = listOf("帮我重构这个 Kotlin 函数")
        )
        assertEquals(emptySet<String>(), codingActive)
        val cold = ToolSchemaGroups.filterByGroups(
            schemas, null, lazyGroupsDefaultOff = true, activeLazyGroups = codingActive
        )
        assertEquals(listOf("read_file"), cold.map { it.function?.name })

        // 用户提及生成视频和日历时，仅激活对应两组，其余低频组保持排除
        val warmActive = ToolSchemaGroups.activeLazyGroupsFrom(
            usedToolNames = emptyList(),
            userTexts = listOf("帮我查一下明天的日历日程", "再帮我生成视频")
        )
        assertEquals(
            setOf(ToolSchemaGroups.GROUP_SYSTEM_INFO, ToolSchemaGroups.GROUP_MEDIA_GEN),
            warmActive
        )
        val warm = ToolSchemaGroups.filterByGroups(
            schemas, null, lazyGroupsDefaultOff = true, activeLazyGroups = warmActive
        )
        assertEquals(
            listOf("read_file", "calendar_events", "generate_video"),
            warm.map { it.function?.name }
        )
    }

    @Test
    fun translationAndExplicitPluginToolNamesActivateLazyGroups() {
        val translateActive = ToolSchemaGroups.activeLazyGroupsFrom(
            usedToolNames = emptyList(),
            userTexts = listOf("帮我把这段话翻译成英文")
        )
        assertTrue(ToolSchemaGroups.GROUP_ROLE_UTILS in translateActive)

        val deepActive = ToolSchemaGroups.activeLazyGroupsFrom(
            usedToolNames = emptyList(),
            userTexts = listOf("请调用 plg_deep_search_code 帮我查一下"),
            enabledToolNames = listOf("plg_deep_search_code", "plg_demo_weather_now")
        )
        assertEquals(setOf(ToolSchemaGroups.GROUP_PLUGIN_DEEP), deepActive)
    }

    @Test
    fun activatorResolvesGroupsAndToolNames() {
        val enabled = setOf("read_file", "plg_deep_search_code", "generate_image", "generate_video")
        assertEquals(
            setOf(ToolSchemaGroups.GROUP_PLUGIN_DEEP, ToolSchemaGroups.GROUP_MEDIA_GEN),
            ToolSchemaGroups.resolveGroupsToActivate(listOf("plg_deep_search_code", "media_gen"), enabled)
        )
        val activator = ToolSchemaGroups.buildActivatorTool(
            listOf(tool("plg_deep_search_code"), tool("generate_image"))
        )
        assertEquals(ToolSchemaGroups.ACTIVATE_TOOLS_NAME, activator.function?.name)
        assertTrue(activator.function!!.description.contains("plg_deep_search_code"))
        assertTrue(activator.function!!.description.contains("generate_image"))
    }
}
