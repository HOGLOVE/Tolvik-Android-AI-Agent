package com.mobileagent.ui.settings.screens

import com.mobileagent.model.PluginUiItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * 插件界面取值表的合并口径。
 *
 * 回归点：原实现只 `putIfAbsent` 不清理，切插件后上一个插件的键还留着，
 * 输入框显示旧值、回传参数带着别人的键。
 */
class PluginUiValuesTest {

    private val screenA = listOf(
        PluginUiItem.Input("host", "主机", "a.example.com"),
        PluginUiItem.Toggle("tls", "TLS", true)
    )
    private val screenB = listOf(
        PluginUiItem.Input("path", "路径", "/api")
    )

    @Test
    fun `初次出现时采用声明值`() {
        val merged = mergePluginUiValues(emptyMap(), screenA)
        assertEquals("a.example.com", merged["host"])
        assertEquals("true", merged["tls"])
    }

    @Test
    fun `用户已改过的值不被声明值覆盖`() {
        val merged = mergePluginUiValues(mapOf("host" to "edited"), screenA)
        assertEquals("edited", merged["host"])
    }

    @Test
    fun `切换插件后旧键被清掉`() {
        val afterA = mergePluginUiValues(emptyMap(), screenA)
        val afterB = mergePluginUiValues(afterA, screenB)
        assertEquals(setOf("path"), afterB.keys)
        assertFalse(afterB.containsKey("host"))
    }

    @Test
    fun `Select 与空屏幕`() {
        val select = listOf(PluginUiItem.Select("mode", "模式", listOf("x", "y"), "y"))
        assertEquals("y", mergePluginUiValues(emptyMap(), select)["mode"])
        assertEquals(emptyMap<String, String>(), mergePluginUiValues(mapOf("k" to "v"), emptyList()))
    }
}
