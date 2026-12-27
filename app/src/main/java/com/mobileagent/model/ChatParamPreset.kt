package com.mobileagent.model

import com.mobileagent.net.supportsTemperature
import com.mobileagent.util.WireJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer

/**
 * 模型参数预设（WP-3.2）。
 *
 * 一套可命名的采样/风格参数，绑定到助手（personaId）生效。刻意**只保存
 * [ChatParamPolicy] 支持的参数**：temperature 与 thinkingLevel 会经过策略层按模型族
 * 归一（锁参族省略 temperature、不支持 none 的模型丢掉 reasoning_effort），
 * 因此预设里存的是用户意图值，实际发请求由策略层决定，不在存储层重复一套白名单。
 *
 * 与 ProviderPreset（供应商连接配置）、RecallPreset（记忆检索模板）是三套互不相关的东西：
 * 这里既不含 Key/端点，也不含检索 TopK。
 */
@Serializable
data class ChatParamPreset(
    val id: String,
    val name: String = "",
    val temperature: Double = 0.7,
    val thinkingLevel: String = "AUTO",
    val verbosity: String = "DEFAULT",
    val perfMode: String = "FAST"
) {
    val isUsable: Boolean get() = id.isNotBlank() && name.isNotBlank()
}

private val paramPresetListSerializer = ListSerializer(ChatParamPreset.serializer())
private val paramPresetJson = WireJson.encoding

fun encodeChatParamPresets(presets: List<ChatParamPreset>): String =
    if (presets.isEmpty()) "" else paramPresetJson.encodeToString(paramPresetListSerializer, presets)

fun decodeChatParamPresets(raw: String?): List<ChatParamPreset> {
    if (raw.isNullOrBlank()) return emptyList()
    return runCatching { paramPresetJson.decodeFromString(paramPresetListSerializer, raw) }
        .getOrDefault(emptyList())
        .filter { it.isUsable }
}

/** 同 id 覆盖、同名替换（按名字认预设，避免两份同名让人选错）。 */
fun upsertChatParamPreset(presets: List<ChatParamPreset>, preset: ChatParamPreset): List<ChatParamPreset> {
    if (!preset.isUsable) return presets
    val cleaned = presets.filterNot { it.id == preset.id || it.name.trim() == preset.name.trim() }
    return cleaned + preset
}

fun nextChatParamPresetId(presets: List<ChatParamPreset>): String {
    val used = presets.map { it.id }.toSet()
    var index = presets.size + 1
    while ("param-$index" in used) index++
    return "param-$index"
}

/**
 * 预设绑定表：personaId -> 预设 id。键是 Long 的字符串形式（-1 = 默认助手，合法）。
 * 用 map 而非在 session 上加列，避免 Room 重建表迁移。
 */
@Serializable
data class ChatParamBindings(val byPersona: Map<String, String> = emptyMap())

private val paramBindingsJson = WireJson.encoding

fun encodeChatParamBindings(bindings: ChatParamBindings): String =
    if (bindings.byPersona.isEmpty()) "" else paramBindingsJson.encodeToString(ChatParamBindings.serializer(), bindings)

fun decodeChatParamBindings(raw: String?): ChatParamBindings {
    if (raw.isNullOrBlank()) return ChatParamBindings()
    return runCatching { paramBindingsJson.decodeFromString(ChatParamBindings.serializer(), raw) }
        .getOrDefault(ChatParamBindings())
}

/** 取某个助手绑定的预设；未绑定返回 null（= 跟随全局设置）。 */
fun bindingForPersona(bindings: ChatParamBindings, personaId: Long): String? = bindings.byPersona[personaId.toString()]

/** 绑定/解绑（传 null 解绑）。纯函数。 */
fun setPersonaBinding(bindings: ChatParamBindings, personaId: Long, presetId: String?): ChatParamBindings {
    val next = bindings.byPersona.toMutableMap()
    if (presetId.isNullOrBlank()) next.remove(personaId.toString()) else next[personaId.toString()] = presetId
    return ChatParamBindings(next)
}

/**
 * 按当前模型归一预设里的 temperature（WP-3.2 与 ChatParamPolicy 对齐的关键）。
 * 锁参族（如 kimi-k3）不接受自定义 temperature，返回 null = 请求省略该字段；
 * 其余模型原样返回。这样预设层与 AgentRunner 的实际发送口径一致，不会各自判一遍族规则。
 */
fun effectiveTemperature(preset: ChatParamPreset, model: String): Double? =
    if (supportsTemperature(model)) preset.temperature else null
