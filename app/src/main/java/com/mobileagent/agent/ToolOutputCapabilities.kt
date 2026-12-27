package com.mobileagent.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

/**
 * 输出能力协商的通用解析器（1.23.33 融合修订版，任务书 Batch 7）。
 *
 * 插件（Java/Kotlin 动态插件、JS 插件、MCP 等）都可以用一段 JSON 声明自己的
 * 输出能力；宿主只认这一套通用字段，不认识任何插件专有字段，也不按插件名分支。
 *
 * 兼容规则（旧插件不声明任何字段时行为完全不变）：
 * - 整段缺失/空串/非法 JSON → [ToolOutputMetadata.DEFAULT]；
 * - 单个字段缺失或类型不符 → 该字段取默认值，不影响其他字段；
 * - 未知字段一律忽略（向前兼容）；
 * - 数值字段做安全钳制，避免插件声明离谱上限把上下文撑爆。
 */
internal fun parseToolOutputCapabilities(raw: String?): ToolOutputMetadata {
    if (raw.isNullOrBlank()) return ToolOutputMetadata.DEFAULT
    val obj = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
        ?: return ToolOutputMetadata.DEFAULT
    val defaults = ToolOutputMetadata.DEFAULT
    return ToolOutputMetadata(
        resultType = obj.string("resultType") ?: defaults.resultType,
        estimatedSizeChars = obj.int("estimatedSizeChars")?.takeIf { it >= 0 },
        supportsPaging = obj.bool("supportsPaging") ?: defaults.supportsPaging,
        supportsOffset = obj.bool("supportsOffset") ?: defaults.supportsOffset,
        supportsCursor = obj.bool("supportsCursor") ?: defaults.supportsCursor,
        supportsSummary = obj.bool("supportsSummary") ?: defaults.supportsSummary,
        rereadableByRef = obj.bool("rereadableByRef") ?: defaults.rereadableByRef,
        suggestedStrategy = obj.string("suggestedStrategy")
            ?.let { name -> ToolOutputStrategy.entries.firstOrNull { it.name.equals(name, ignoreCase = true) } }
            ?: defaults.suggestedStrategy,
        maxPageChars = (obj.int("maxPageChars") ?: defaults.maxPageChars)
            .coerceIn(1, ToolOutputMetadata.DEFAULT_MAX_PAGE_CHARS),
        structuredData = obj.bool("structuredData") ?: defaults.structuredData,
        extras = (obj["extras"] as? JsonObject)?.entries
            ?.take(MAX_CAPABILITY_EXTRA_KEYS)
            ?.mapNotNull { (k, v) ->
                (v as? JsonPrimitive)?.let {
                    k.take(MAX_CAPABILITY_EXTRA_KEY_CHARS) to it.content.take(MAX_CAPABILITY_EXTRA_VALUE_CHARS)
                }
            }
            ?.toMap()
            ?: defaults.extras
    )
}

internal const val MAX_CAPABILITY_EXTRA_KEYS = 8
internal const val MAX_CAPABILITY_EXTRA_KEY_CHARS = 64
internal const val MAX_CAPABILITY_EXTRA_VALUE_CHARS = 128

private fun JsonObject.string(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull

private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull