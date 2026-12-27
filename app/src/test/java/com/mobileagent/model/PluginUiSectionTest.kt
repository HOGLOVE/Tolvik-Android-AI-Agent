package com.mobileagent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.23.5：声明式 UI 的 section 分区与 button variant。 */
class PluginUiSectionTest {

    @Test
    fun parsesSectionWithTitleDescriptionAndItems() {
        val raw = """
            {
              "title": "示例插件",
              "items": [
                {
                  "type": "section",
                  "title": "官方登录",
                  "description": "在浏览器完成授权",
                  "items": [
                    { "type": "text", "text": "已登录：a@b.com" },
                    { "type": "button", "label": "登录", "action": "login", "variant": "primary" },
                    { "type": "divider" }
                  ]
                }
              ]
            }
        """.trimIndent()

        val screen = parsePluginUi(raw)!!

        assertEquals(1, screen.items.size)
        val section = screen.items[0] as PluginUiItem.Section
        assertEquals("官方登录", section.title)
        assertEquals("在浏览器完成授权", section.description)
        assertEquals(3, section.items.size)
        assertEquals("已登录：a@b.com", (section.items[0] as PluginUiItem.Text).text)
        assertEquals("login", (section.items[1] as PluginUiItem.Button).action)
        assertEquals(PluginButtonVariant.Primary, (section.items[1] as PluginUiItem.Button).variant)
        assertEquals(PluginUiItem.Divider, section.items[2])
    }

    @Test
    fun sectionSupportsInputToggleSelectAndKeepsSensitiveFlag() {
        val raw = """
            {
              "items": [
                {
                  "type": "section",
                  "title": "手动 API Key",
                  "items": [
                    { "type": "input", "key": "key", "label": "API Key", "value": "", "sensitive": true },
                    { "type": "toggle", "key": "enabled", "label": "启用", "value": true },
                    { "type": "select", "key": "model", "label": "模型", "options": ["a", "b"], "value": "b" }
                  ]
                }
              ]
            }
        """.trimIndent()

        val section = parsePluginUi(raw)!!.items.single() as PluginUiItem.Section

        assertEquals(3, section.items.size)
        assertTrue((section.items[0] as PluginUiItem.Input).sensitive)
        assertEquals("enabled", (section.items[1] as PluginUiItem.Toggle).key)
        assertEquals(listOf("a", "b"), (section.items[2] as PluginUiItem.Select).options)
        assertEquals("", section.description)
    }

    @Test
    fun buttonVariantDefaultsToSecondaryAndAcceptsAllThree() {
        val raw = """
            {
              "items": [
                { "type": "button", "label": "旧按钮", "action": "old" },
                { "type": "button", "label": "主操作", "action": "go", "variant": "primary" },
                { "type": "button", "label": "删除账号", "action": "delete", "variant": "danger" },
                { "type": "button", "label": "次操作", "action": "other", "variant": "secondary" }
              ]
            }
        """.trimIndent()

        val buttons = parsePluginUi(raw)!!.items.filterIsInstance<PluginUiItem.Button>()

        assertEquals(4, buttons.size)
        assertEquals(PluginButtonVariant.Secondary, buttons[0].variant)
        assertEquals(PluginButtonVariant.Primary, buttons[1].variant)
        assertEquals(PluginButtonVariant.Danger, buttons[2].variant)
        assertEquals(PluginButtonVariant.Secondary, buttons[3].variant)
        // data class 默认值：旧的构造方式（两个参数）继续可用
        assertEquals(PluginButtonVariant.Secondary, PluginUiItem.Button("x", "y").variant)
    }

    @Test
    fun unknownVariantFallsBackToSecondary() {
        val raw = """{ "items": [ { "type": "button", "label": "x", "action": "y", "variant": "glowing" } ] }"""
        val button = parsePluginUi(raw)!!.items.single() as PluginUiItem.Button
        assertEquals(PluginButtonVariant.Secondary, button.variant)
    }

    /** 旧插件（没有 section，元素平铺）解析结果必须与 1.23.4 完全一致。 */
    @Test
    fun legacyFlatFormatStillParses() {
        val raw = """
            {
              "title": "旧界面",
              "items": [
                { "type": "heading", "text": "标题" },
                { "type": "text", "text": "说明" },
                { "type": "input", "key": "k", "label": "键", "value": "v" },
                { "type": "toggle", "key": "t", "label": "开关", "value": false },
                { "type": "select", "key": "s", "label": "选择", "options": ["a"], "value": "a" },
                { "type": "divider" },
                { "type": "button", "label": "保存", "action": "save" }
              ]
            }
        """.trimIndent()

        val screen = parsePluginUi(raw)!!

        assertEquals("旧界面", screen.title)
        assertEquals(7, screen.items.size)
        assertEquals(PluginUiItem.Heading("标题"), screen.items[0])
        assertEquals(PluginUiItem.Text("说明"), screen.items[1])
        assertEquals(PluginUiItem.Input("k", "键", "v"), screen.items[2])
        assertEquals(PluginUiItem.Toggle("t", "开关", false), screen.items[3])
        assertEquals(PluginUiItem.Select("s", "选择", listOf("a"), "a"), screen.items[4])
        assertEquals(PluginUiItem.Divider, screen.items[5])
        // 旧格式没有 variant，等价于显式 secondary
        assertEquals(PluginUiItem.Button("保存", "save", PluginButtonVariant.Secondary), screen.items[6])
    }

    /** 只允许一层：section 内的 section 被忽略，兄弟元素照常保留。 */
    @Test
    fun nestedSectionIsIgnoredButSiblingsSurvive() {
        val raw = """
            {
              "items": [
                {
                  "type": "section",
                  "title": "外层",
                  "items": [
                    { "type": "text", "text": "前" },
                    {
                      "type": "section",
                      "title": "内层",
                      "items": [ { "type": "text", "text": "不该出现" } ]
                    },
                    { "type": "button", "label": "后", "action": "after" }
                  ]
                }
              ]
            }
        """.trimIndent()

        val outer = parsePluginUi(raw)!!.items.single() as PluginUiItem.Section

        assertEquals("外层", outer.title)
        assertEquals(2, outer.items.size)
        assertEquals(PluginUiItem.Text("前"), outer.items[0])
        assertEquals("after", (outer.items[1] as PluginUiItem.Button).action)
        assertTrue(outer.items.none { it is PluginUiItem.Section })
    }

    /** 坏子项（非对象、未知类型、字段畸形）不影响 section 其他元素，也不影响同层其他 section。 */
    @Test
    fun brokenChildrenDoNotBreakSection() {
        val raw = """
            {
              "items": [
                {
                  "type": "section",
                  "title": "混合",
                  "description": { "oops": 1 },
                  "items": [
                    "not an object",
                    { "type": "video" },
                    { "type": "input" },
                    { "type": "button", "label": null, "action": {}, "variant": 7 },
                    { "type": "text", "text": "还在" }
                  ]
                },
                { "type": "section", "title": "第二块", "items": [] }
              ]
            }
        """.trimIndent()

        val screen = parsePluginUi(raw)!!

        assertEquals(2, screen.items.size)
        val first = screen.items[0] as PluginUiItem.Section
        assertEquals("混合", first.title)
        assertEquals("", first.description)
        assertEquals(3, first.items.size)
        assertEquals(PluginUiItem.Input("", "", ""), first.items[0])
        assertEquals(PluginUiItem.Button("", "", PluginButtonVariant.Secondary), first.items[1])
        assertEquals(PluginUiItem.Text("还在"), first.items[2])
        val second = screen.items[1] as PluginUiItem.Section
        assertEquals("第二块", second.title)
        assertEquals(emptyList<PluginUiItem>(), second.items)
    }

    @Test
    fun sectionWithMissingItemsIsEmpty() {
        val raw = """{ "items": [ { "type": "section", "title": "空" } ] }"""
        val section = parsePluginUi(raw)!!.items.single() as PluginUiItem.Section
        assertEquals("空", section.title)
        assertEquals(emptyList<PluginUiItem>(), section.items)
    }

    /** section 没有 title 也能用（只当卡片容器），不被当成未知类型丢弃。 */
    @Test
    fun sectionWithoutTitleIsKept() {
        val raw = """{ "items": [ { "type": "section", "items": [ { "type": "text", "text": "内容" } ] } ] }"""
        val section = parsePluginUi(raw)!!.items.single() as PluginUiItem.Section
        assertEquals("", section.title)
        assertEquals("内容", (section.items.single() as PluginUiItem.Text).text)
    }

    @Test
    fun topLevelUnknownTypesStillIgnored() {
        val raw = """{ "items": [ { "type": "section", "items": [] }, { "type": "chart" }, "x" ] }"""
        assertEquals(1, parsePluginUi(raw)!!.items.size)
    }

    @Test
    fun invalidRootJsonReturnsNull() {
        assertNull(parsePluginUi("["))
        assertNull(parsePluginUi("null"))
    }
}
