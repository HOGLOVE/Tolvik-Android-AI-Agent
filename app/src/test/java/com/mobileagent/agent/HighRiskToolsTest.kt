package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HighRiskToolsTest {

    // 单例里有可变插件名单，每个用例前后都清空，避免互相污染。
    private fun reset() = HighRiskTools.clearPluginTools()

    @Test
    fun shellAndDeviceAreHighRisk() {
        reset()
        assertTrue(HighRiskTools.isHighRisk("run_shell"))
        assertTrue(HighRiskTools.isHighRisk("device"))
    }

    @Test
    fun readOnlyAndNoteToolsAreNotHighRisk() {
        reset()
        listOf("read_file", "http_fetch", "memory", "todo", "search").forEach {
            assertFalse(it, HighRiskTools.isHighRisk(it))
        }
    }

    @Test
    fun replacePluginToolsOverwritesWholeSet() {
        reset()
        HighRiskTools.registerPluginTools(listOf("plg_aaaa_old1", "plg_aaaa_old2"))
        assertTrue(HighRiskTools.isHighRisk("plg_aaaa_old1"))
        assertTrue(HighRiskTools.isHighRisk("plg_aaaa_old2"))

        // 整表替换：卸载/禁用/取消信任后，旧名字不再命中，只留新集合。
        HighRiskTools.replacePluginTools(listOf("plg_bbbb_new1"))
        assertFalse("旧工具已卸载，不应再命中", HighRiskTools.isHighRisk("plg_aaaa_old1"))
        assertFalse(HighRiskTools.isHighRisk("plg_aaaa_old2"))
        assertTrue(HighRiskTools.isHighRisk("plg_bbbb_new1"))
        assertEquals(setOf("plg_bbbb_new1"), HighRiskTools.pluginToolNames())
    }

    @Test
    fun replacePluginToolsWithEmptyClearsAll() {
        reset()
        HighRiskTools.registerPluginTools(listOf("plg_cccc_x"))
        assertTrue(HighRiskTools.isHighRisk("plg_cccc_x"))
        HighRiskTools.replacePluginTools(emptyList())
        assertFalse(HighRiskTools.isHighRisk("plg_cccc_x"))
        assertTrue(HighRiskTools.pluginToolNames().isEmpty())
    }

    @Test
    fun unregisterPluginToolsRemovesOnlyNamed() {
        reset()
        HighRiskTools.registerPluginTools(listOf("plg_dddd_a", "plg_dddd_b", "plg_dddd_c"))
        HighRiskTools.unregisterPluginTools(listOf("plg_dddd_b", "不存在"))
        assertTrue(HighRiskTools.isHighRisk("plg_dddd_a"))
        assertFalse(HighRiskTools.isHighRisk("plg_dddd_b"))
        assertTrue(HighRiskTools.isHighRisk("plg_dddd_c"))
        assertEquals(setOf("plg_dddd_a", "plg_dddd_c"), HighRiskTools.pluginToolNames())
        reset()
    }

    @Test
    fun registerAndReplaceIgnoreBlankNames() {
        reset()
        HighRiskTools.replacePluginTools(listOf("  ", "", "plg_eeee_ok"))
        assertEquals(setOf("plg_eeee_ok"), HighRiskTools.pluginToolNames())
        reset()
    }
}
