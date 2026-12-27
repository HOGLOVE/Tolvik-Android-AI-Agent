package com.mobileagent.agent.plugin

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 动态插件的类可见性白名单：插件能拿到的宿主类只有插件契约本身，
 * 其余 com.mobileagent 内部类（DB / 仓库 / 宿主桥）必须拒绝。
 */
class PluginClassVisibilityTest {

    @Test
    fun `插件契约对插件可见`() {
        assertTrue(isClassVisibleToPlugin("com.mobileagent.agent.plugin.PluginEntry"))
        assertTrue(isClassVisibleToPlugin("com.mobileagent.agent.plugin.PluginTool"))
    }

    @Test
    fun `宿主内部类不可见`() {
        assertFalse(isClassVisibleToPlugin("com.mobileagent.data.prefs.SettingsStore"))
        assertFalse(isClassVisibleToPlugin("com.mobileagent.agent.plugin.PluginLoader"))
        assertFalse(isClassVisibleToPlugin("com.mobileagent.agent.plugin.js.AndroidHostBridge"))
        assertFalse(isClassVisibleToPlugin("com.mobileagent.model.PluginManifest"))
    }

    @Test
    fun `语言与平台运行时放行`() {
        assertTrue(isClassVisibleToPlugin("java.lang.String"))
        assertTrue(isClassVisibleToPlugin("kotlin.Unit"))
        assertTrue(isClassVisibleToPlugin("android.app.Activity"))
    }

    @Test
    fun `数组按元素类型判定`() {
        assertTrue(isClassVisibleToPlugin("[Ljava.lang.String;"))
        assertFalse(isClassVisibleToPlugin("[Lcom.mobileagent.data.db.AgentDatabase;"))
    }
}
