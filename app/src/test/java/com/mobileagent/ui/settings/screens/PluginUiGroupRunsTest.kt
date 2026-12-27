package com.mobileagent.ui.settings.screens

import com.mobileagent.model.PluginButtonVariant
import com.mobileagent.model.PluginUiItem
import org.junit.Assert.assertEquals
import org.junit.Test

/** 1.23.5：按钮「最多两个一行」的分组规则，以及 section 内取值合并。 */
class PluginUiGroupRunsTest {

    private fun btn(label: String) = PluginUiItem.Button(label, label)

    private fun groups(items: List<PluginUiItem>): List<List<String>> =
        groupRuns(items, { it is PluginUiItem.Button })
            .map { row -> row.map { if (it is PluginUiItem.Button) it.label else "|" } }

    @Test
    fun consecutiveButtonsWrapTwoPerRow() {
        val items = listOf(btn("a"), btn("b"), btn("c"), btn("d"), btn("e"))
        assertEquals(listOf(listOf("a", "b"), listOf("c", "d"), listOf("e")), groups(items))
    }

    @Test
    fun singleButtonStaysAlone() {
        assertEquals(listOf(listOf("a")), groups(listOf(btn("a"))))
    }

    @Test
    fun nonButtonBreaksTheRun() {
        val items = listOf(
            btn("a"),
            PluginUiItem.Text("说明"),
            btn("b"),
            btn("c")
        )
        assertEquals(listOf(listOf("a"), listOf("|"), listOf("b", "c")), groups(items))
    }

    @Test
    fun emptyListYieldsNoRows() {
        assertEquals(emptyList<List<String>>(), groups(emptyList()))
    }

    @Test
    fun variantDoesNotAffectGrouping() {
        val items = listOf(
            PluginUiItem.Button("保存", "save", PluginButtonVariant.Primary),
            PluginUiItem.Button("删除", "delete", PluginButtonVariant.Danger),
            PluginUiItem.Button("取消", "cancel", PluginButtonVariant.Secondary)
        )
        assertEquals(listOf(listOf("保存", "删除"), listOf("取消")), groups(items))
    }

    @Test
    fun mergeIncludesSectionChildren() {
        val items = listOf(
            PluginUiItem.Text("账号列表"),
            PluginUiItem.Section(
                title = "账号 A",
                description = "已启用",
                items = listOf(
                    PluginUiItem.Input("a.key", "Key", "declared"),
                    PluginUiItem.Toggle("a.enabled", "启用", true),
                    PluginUiItem.Select("a.model", "模型", listOf("x", "y"), "y")
                )
            )
        )

        val merged = mergePluginUiValues(emptyMap(), items)

        assertEquals("declared", merged["a.key"])
        assertEquals("true", merged["a.enabled"])
        assertEquals("y", merged["a.model"])
    }

    @Test
    fun userEditedValuesInsideSectionWin() {
        val items = listOf(
            PluginUiItem.Section(
                title = "账号 A",
                description = "",
                items = listOf(PluginUiItem.Input("a.key", "Key", "declared"))
            )
        )

        assertEquals("typed", mergePluginUiValues(mapOf("a.key" to "typed"), items)["a.key"])
    }

    /** 切插件（或 section 换了一批 key）时，只在旧 section 里的键必须被清掉。 */
    @Test
    fun staleKeysFromSectionAreDropped() {
        val old = listOf(
            PluginUiItem.Section("旧", "", listOf(PluginUiItem.Input("old.host", "H", "h")))
        )
        val new = listOf(
            PluginUiItem.Section("新", "", listOf(PluginUiItem.Input("new.path", "P", "p")))
        )

        val afterOld = mergePluginUiValues(emptyMap(), old)
        val afterNew = mergePluginUiValues(afterOld, new)

        assertEquals(setOf("new.path"), afterNew.keys)
    }
}
