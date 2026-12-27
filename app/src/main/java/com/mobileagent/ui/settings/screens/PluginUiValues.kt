package com.mobileagent.ui.settings.screens

import com.mobileagent.model.PluginUiItem

/**
 * 插件界面的取值表：把声明式 items 里的初始值合进已有状态。
 *
 * 为什么要有这个纯函数：原来在 `LaunchedEffect(screen)` 里逐个 `putIfAbsent`，
 * 只增不删——切到另一个插件（或插件刷新后 key 变了）时，上一个插件的键还留在 map 里，
 * 界面上表现为「输入框残留旧值」，回传给插件的参数也带着别人的键。
 *
 * 规则：**只保留当前 items 里出现过的键**，值仍优先沿用用户已改过的（[existing]），
 * 初次出现才用声明值。section（卡片分区）里的元素同样参与合并，否则卡片化之后
 * 输入框的声明初值会整块丢掉。
 */
internal fun mergePluginUiValues(
    existing: Map<String, String>,
    items: List<PluginUiItem>
): Map<String, String> {
    val merged = LinkedHashMap<String, String>()
    items.forEach { item ->
        when (item) {
            is PluginUiItem.Input -> merged[item.key] = existing[item.key] ?: item.value
            is PluginUiItem.Toggle -> merged[item.key] = existing[item.key] ?: item.value.toString()
            is PluginUiItem.Select -> merged[item.key] = existing[item.key] ?: item.value
            is PluginUiItem.Section -> merged.putAll(mergePluginUiValues(existing, item.items))
            else -> Unit
        }
    }
    return merged
}
