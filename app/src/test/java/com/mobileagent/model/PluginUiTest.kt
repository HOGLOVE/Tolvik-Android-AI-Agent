package com.mobileagent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class PluginUiTest {

    @Test
    fun parsesAllElementTypes() {
        val raw = """
            {
              "title": "设置",
              "items": [
                { "type": "heading", "text": "标题" },
                { "type": "text", "text": "说明文字" },
                { "type": "input", "key": "city", "label": "城市", "value": "北京" },
                { "type": "toggle", "key": "on", "label": "启用", "value": true },
                { "type": "select", "key": "mode", "label": "模式", "options": ["a", "b"], "value": "b" },
                { "type": "divider" },
                { "type": "button", "label": "保存", "action": "save" }
              ]
            }
        """.trimIndent()

        val screen = parsePluginUi(raw)!!

        assertEquals("设置", screen.title)
        assertEquals(7, screen.items.size)
        assertTrue(screen.items[2] is PluginUiItem.Input)
        assertEquals("city", (screen.items[2] as PluginUiItem.Input).key)
        assertEquals(true, (screen.items[3] as PluginUiItem.Toggle).value)
        assertEquals(listOf("a", "b"), (screen.items[4] as PluginUiItem.Select).options)
        assertEquals("save", (screen.items[6] as PluginUiItem.Button).action)
    }

    @Test
    fun ignoresUnknownElementTypes() {
        val raw = """{ "title": "t", "items": [ { "type": "video" }, { "type": "text", "text": "ok" } ] }"""
        val screen = parsePluginUi(raw)!!
        assertEquals(1, screen.items.size)
        assertEquals("ok", (screen.items[0] as PluginUiItem.Text).text)
    }

    @Test
    fun returnsNullOnInvalidJson() {
        assertNull(parsePluginUi("not json"))
    }

    /** 畸形字段不能让解析抛异常（此前 `jsonPrimitive` 对非字符串元素会抛 → 应用崩溃）。 */
    @Test
    fun survivesMalformedFields() {
        val raw = """
            {
              "title": { "oops": 1 },
              "items": [
                { "type": "select", "key": [], "options": [ { "a": 1 }, "ok", 3 ], "value": 9 },
                { "type": "button", "label": null, "action": {} },
                { "type": "input" },
                "not an object"
              ]
            }
        """.trimIndent()

        val screen = parsePluginUi(raw)!!

        assertEquals("", screen.title)
        assertEquals(3, screen.items.size)
        val select = screen.items[0] as PluginUiItem.Select
        assertEquals("", select.key)
        // 非字符串元素（对象）被跳过，数字作为 primitive 保留
        assertEquals(listOf("ok", "3"), select.options)
    }

    @Test
    fun parses_sensitive_input_flag_and_defaults_to_false() {
        val sensitive = parsePluginUi("""{"title":"test","items":[{"type":"input","key":"token","label":"Token","value":"","sensitive":true}]}""")
        val input = sensitive?.items?.filterIsInstance<PluginUiItem.Input>()?.single()
        assertTrue(input?.sensitive == true)

        val ordinary = parsePluginUi("""{"items":[{"type":"input","key":"name","label":"Name","value":"demo"}]}""")
        val ordinaryInput = ordinary?.items?.filterIsInstance<PluginUiItem.Input>()?.single()
        assertFalse(ordinaryInput?.sensitive == true)
    }
}
