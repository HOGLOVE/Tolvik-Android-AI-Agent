package com.mobileagent.ui.panels

import com.mobileagent.model.ModelOption

/** 收藏键：`providerId|model`，避免不同供应商下的同名模型互相影响。 */
fun ModelOption.favoriteKey(): String = "$providerId|$model"

/** 模型浮层的搜索过滤与分组（纯函数，可 JVM 单测）。 */
object ModelPickerFilter {

    /**
     * 判断某个选项是不是「当前选中项」。
     *
     * 必须同时比供应商：不同供应商下同名模型很常见（glm-5.3、deepseek-v4…），
     * 只比模型名会让同一行的卡片在多个供应商分组里同时点亮（蓝色卡片 + 「当前」徽标）。
     * [currentProviderId] 为空表示调用方不知道当前供应商，此时退化成只比模型名（旧行为）。
     */
    fun isCurrent(
        option: ModelOption,
        currentModel: String,
        currentProviderId: String?
    ): Boolean {
        if (option.model.isBlank() || currentModel.isBlank()) return false
        if (option.model != currentModel) return false
        return currentProviderId.isNullOrBlank() || option.providerId == currentProviderId
    }

    /**
     * 按模型名或供应商名模糊匹配（忽略大小写；[query] 去空白后为空则不过滤），
     * 结果按供应商分组并保持传入顺序。
     */
    /**
     * 按模型名或供应商名模糊匹配（忽略大小写；[query] 去空白后为空则不过滤），
     * 结果按供应商分组；若给出 [currentProviderId]，当前供应商所在分组置顶，其余保持传入顺序。
     */
    fun filterAndGroup(
        options: List<ModelOption>,
        query: String,
        currentProviderId: String? = null
    ): List<Pair<String, List<ModelOption>>> {
        val keyword = query.trim()
        val matched = if (keyword.isEmpty()) {
            options
        } else {
            options.filter { option ->
                option.model.contains(keyword, ignoreCase = true) ||
                    option.providerName.contains(keyword, ignoreCase = true)
            }
        }
        val groups = LinkedHashMap<String, MutableList<ModelOption>>()
        matched.forEach { option ->
            groups.getOrPut(option.providerName) { mutableListOf() }.add(option)
        }
        val list = groups.map { (name, models) -> name to models.toList() }
        if (currentProviderId.isNullOrBlank()) return list
        return list.sortedByDescending { (_, models) ->
            models.any { it.providerId == currentProviderId }
        }
    }

    /**
     * 返回当前可见的已收藏模型（仅无搜索关键词时置顶展示，避免搜索结果重复出现）。
     */
    fun favoriteOptions(
        options: List<ModelOption>,
        favoriteKeys: List<String>,
        query: String
    ): List<ModelOption> {
        if (query.isNotBlank() || favoriteKeys.isEmpty()) return emptyList()
        val favSet = favoriteKeys.toSet()
        return options.filter { it.favoriteKey() in favSet }
    }
}
