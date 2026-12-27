package com.mobileagent.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginVersionTest {

    @Test
    fun `equal versions compare zero`() {
        assertEquals(0, PluginVersion.compare("1.2.3", "1.2.3"))
        assertEquals(0, PluginVersion.compare("v1.2", "1.2"))
    }

    @Test
    fun `numeric ordering`() {
        assertEquals(-1, PluginVersion.compare("1.2.3", "1.2.4"))
        assertEquals(1, PluginVersion.compare("1.10.0", "1.9.0"))
        // 缺字段补 0：1.2 == 1.2.0
        assertEquals(0, PluginVersion.compare("1.2", "1.2.0"))
    }

    @Test
    fun `prerelease is older than same-number release`() {
        assertEquals(-1, PluginVersion.compare("1.2.3-beta", "1.2.3"))
        assertEquals(1, PluginVersion.compare("1.2.3", "1.2.3-beta"))
    }

    @Test
    fun `unparsable returns null`() {
        assertNullSafe("abc", "1.0")
        assertNullSafe("1.0", "")
        assertNullSafe("  ", "1.0")
    }

    private fun assertNullSafe(a: String, b: String) {
        val result = PluginVersion.compare(a, b)
        org.junit.Assert.assertNull(result)
    }

    @Test
    fun `hasUpdate only when remote is strictly newer`() {
        assertTrue(PluginVersion.hasUpdate("1.0.0", "1.0.1"))
        assertTrue(PluginVersion.hasUpdate("1.2.3-beta", "1.2.3"))
        assertFalse(PluginVersion.hasUpdate("1.0.1", "1.0.0"))
        assertFalse(PluginVersion.hasUpdate("1.0.0", "1.0.0"))
        // 解析失败时保守不提示
        assertFalse(PluginVersion.hasUpdate("abc", "1.0.0"))
    }

    @Test
    fun `trailing junk is ignored`() {
        assertEquals(0, PluginVersion.compare("1.0.0", "1.0.0 (build 42)"))
    }
}
