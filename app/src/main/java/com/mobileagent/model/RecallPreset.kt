package com.mobileagent.model

import com.mobileagent.util.WireJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer

/**
 * 一套「记忆检索模板」（1.19.3）。
 *
 * 用户可能在不同场景要不同的检索口径：写代码时想命中「项目」「事实」，
 * 闲聊时只想命中「偏好」。把检索策略整体存成命名模板，一键切换，
 * 而不是每次手调 TopK / 顺序 / 触发词。
 *
 * 与 [MemoryRecallPrefs] 的关系：默认模板的取值就是当前生效的配置；
 * 激活某个模板时把它复制进 prefs，因此**运行时只有一条路径**（prefs），
 * 模板只是「预置值」，不引入第二套读取逻辑。
 */
@Serializable
data class RecallPreset(
    val id: String,
    val name: String = "",
    val categoryOrder: List<String> = emptyList(),
    val triggers: Map<String, List<String>> = emptyMap(),
    val topK: Int = 8,
    val perCategoryQuota: Int = 3,
    /**
     * 注入字符预算（1.23.99）。
     *
     * **必须带默认值**：旧版本存下的模板 JSON 里没有这个字段，靠默认值才能反序列化成功；
     * 缺了它老用户的模板会在升级后整份读不出来（decodeRecallPresets 走 catch 退回空列表，
     * 用户看到的是「模板全没了」）。
     */
    val budgetChars: Int = com.mobileagent.data.repo.MemoryRecallConfig.DEFAULT_BUDGET_CHARS
) {
    val isUsable: Boolean get() = id.isNotBlank() && name.isNotBlank()
}

private val recallPresetListSerializer = ListSerializer(RecallPreset.serializer())
private val recallPresetJson = WireJson.encoding

/** 模板列表编码：空列表存空串，省得存一个 "[]" 还要区分「没配过」。 */
fun encodeRecallPresets(presets: List<RecallPreset>): String =
    if (presets.isEmpty()) "" else recallPresetJson.encodeToString(recallPresetListSerializer, presets)

/** 解析模板列表；坏 JSON 一律退回空列表，不能让设置页整体崩掉。 */
fun decodeRecallPresets(raw: String?): List<RecallPreset> {
    if (raw.isNullOrBlank()) return emptyList()
    return runCatching { recallPresetJson.decodeFromString(recallPresetListSerializer, raw) }
        .getOrDefault(emptyList())
        .filter { it.isUsable }
}

/**
 * 新建/覆盖一套模板（纯函数）。
 *
 * 同 id 覆盖、否则追加；名字相同的旧项会被替换掉——用户按名字认模板，
 * 允许两份同名的东西只会让人选错。
 */
fun upsertRecallPreset(presets: List<RecallPreset>, preset: RecallPreset): List<RecallPreset> {
    if (!preset.isUsable) return presets
    val cleaned = presets.filterNot { it.id == preset.id || it.name.trim() == preset.name.trim() }
    return cleaned + preset
}

/** 生成一个不与现有 id 冲突的模板 id（按序号递增，纯函数便于单测）。 */
fun nextRecallPresetId(presets: List<RecallPreset>): String {
    val used = presets.map { it.id }.toSet()
    var index = presets.size + 1
    while ("preset-$index" in used) index++
    return "preset-$index"
}
