package com.mobileagent.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

/**
 * 通用联网能力声明（1.23.35，任务书 3.3.1）。
 *
 * 宿主只认这一套中立字段：供应商原生工具、插件、内置适配器都可以声明自己是否支持
 * 搜索 / URL 阅读 / 分页 / 完整结果引用。执行链路不出现任何供应商名或插件名分支。
 *
 * 全部字段可选、带安全默认值：
 * - 缺省能力为 false（不具备），绝不能把「未声明」当成支持；
 * - [maxResultSize] 为 0 表示未声明上限，调用方使用宿主安全上限。
 */
data class WebCapabilities(
    val supportsSearch: Boolean = false,
    val supportsReadUrl: Boolean = false,
    val supportsPagination: Boolean = false,
    val supportsResultReference: Boolean = false,
    val supportedContentTypes: Set<String> = emptySet(),
    val maxResultSize: Int = 0
) {
    /** 是否至少提供一种联网能力。 */
    val available: Boolean get() = supportsSearch || supportsReadUrl

    /**
     * 合并多个来源的能力：布尔字段取或，内容类型取并集，大小上限取声明过的最大值。
     * 合并结果只用于能力展示与工具注册判定，具体调用仍由各适配器自己执行。
     */
    fun merge(other: WebCapabilities): WebCapabilities = WebCapabilities(
        supportsSearch = supportsSearch || other.supportsSearch,
        supportsReadUrl = supportsReadUrl || other.supportsReadUrl,
        supportsPagination = supportsPagination || other.supportsPagination,
        supportsResultReference = supportsResultReference || other.supportsResultReference,
        supportedContentTypes = (supportedContentTypes + other.supportedContentTypes)
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toSet(),
        maxResultSize = maxOf(maxResultSize, other.maxResultSize)
    )

    /** 一行可读摘要（日志/诊断用，不含 URL 与正文）。 */
    fun describe(): String = buildString {
        append("search=").append(supportsSearch)
        append(" read_url=").append(supportsReadUrl)
        append(" paging=").append(supportsPagination)
        append(" result_ref=").append(supportsResultReference)
        if (supportedContentTypes.isNotEmpty()) {
            append(" types=").append(supportedContentTypes.sorted().joinToString("/"))
        }
        if (maxResultSize > 0) append(" max_result_size=").append(maxResultSize)
    }

    companion object {
        val NONE = WebCapabilities()

        /** 兼容 plan 中的 snake_case 与插件常用的 camelCase；未知字段忽略。 */
        fun parse(raw: String?): WebCapabilities {
            if (raw.isNullOrBlank()) return NONE
            val obj = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
                ?: return NONE
            return parse(obj)
        }

        fun parse(obj: JsonObject): WebCapabilities {
            fun bool(vararg keys: String): Boolean =
                keys.firstNotNullOfOrNull { key -> (obj[key] as? JsonPrimitive)?.booleanOrNull } ?: false

            fun int(vararg keys: String): Int =
                keys.firstNotNullOfOrNull { key -> (obj[key] as? JsonPrimitive)?.intOrNull } ?: 0

            val types = (obj["supported_content_types"] ?: obj["supportedContentTypes"]) as? JsonArray
            return WebCapabilities(
                supportsSearch = bool("supports_search", "supportsSearch"),
                supportsReadUrl = bool("supports_read_url", "supportsReadUrl"),
                supportsPagination = bool("supports_pagination", "supportsPagination"),
                supportsResultReference = bool("supports_result_reference", "supportsResultReference"),
                supportedContentTypes = types.orEmpty()
                    .mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
                    .map { it.trim().lowercase() }
                    .filter { it.isNotEmpty() }
                    .toSet(),
                // 负值没有意义：钳到 0（未声明）。
                maxResultSize = int("max_result_size", "maxResultSize").coerceAtLeast(0)
            )
        }
    }
}
