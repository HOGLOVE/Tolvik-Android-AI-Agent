package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginToolNameTest {
    @Test fun pluginIdsWithPunctuationProduceApiCompatibleFunctionNames() {
        val name = pluginToolName("wb.hub", "wb_accounts")
        assertEquals("plg_wb_h_wb_accounts", name)
        assertTrue(name.matches(Regex("^[A-Za-z0-9_-]{1,64}$")))
    }

    @Test fun arbitraryToolNamesAreSanitizedAndBounded() {
        val name = pluginToolName("插件/abc", "tool name/with.dots".repeat(8))
        assertTrue(name.matches(Regex("^[A-Za-z0-9_-]{1,64}$")))
        assertTrue(name.length <= 64)
    }

    @Test fun declaredToolPrefixReplacesIdDerivedNamespace() {
        assertEquals("plg_hub_accounts", pluginToolName("wb.hub", "accounts", "hub"))
        assertEquals("plg_hub_accounts", pluginToolName("wb.hub", "accounts", " hub "))
        assertTrue(pluginToolName("wb.hub", "accounts", "hub").matches(Regex("^[A-Za-z0-9_-]{1,64}$")))
    }

    @Test fun blankOrIllegalToolPrefixFallsBackToIdRule() {
        assertEquals("plg_wb_h_accounts", pluginToolName("wb.hub", "accounts", ""))
        assertEquals("plg_wb_h_accounts", pluginToolName("wb.hub", "accounts", "   "))
        // 非法字符按 function.name 字符集替换，不能原样拼进请求
        assertEquals("plg_a_b_c_x", pluginToolName("wb.hub", "x", "a.b/c"))
    }

    @Test fun longToolPrefixStillBoundedTo64() {
        val name = pluginToolName("p", "t".repeat(200), "x".repeat(200))
        assertTrue(name.length <= 64)
        assertTrue(name.matches(Regex("^[A-Za-z0-9_-]{1,64}$")))
    }

    @Test fun legacyJsPluginToolNamesMigrateToDeclaredToolPrefix() {
        val loaded = setOf("plg_hub_chat", "plg_hub_quota", "plg_hub_models", "plg_hub_accounts")
        val enabled = setOf("plg_wb_h_chat", "plg_wb_h_quota", "plg_wb_h_models", "plg_wb_h_accounts", "run_shell")
        val (remove, add) = com.mobileagent.agent.extension.computeLegacyPluginToolMigrations(
            pluginId = "wb.hub",
            toolPrefix = "hub",
            manifestToolNames = emptyList(),
            loadedToolNames = loaded,
            enabledTools = enabled
        )
        assertEquals(setOf("plg_wb_h_chat", "plg_wb_h_quota", "plg_wb_h_models", "plg_wb_h_accounts"), remove)
        assertEquals(loaded, add)
    }
}
