package com.mobileagent.agent.web

import com.mobileagent.agent.AgentTool
import com.mobileagent.agent.pluginToolName
import com.mobileagent.model.InstalledPlugin
import com.mobileagent.model.PluginWebSpec
import com.mobileagent.model.WebCapabilities
import com.mobileagent.util.WireJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * 把插件 manifest 声明的联网能力适配成通用 [WebAccessAdapter]。
 *
 * 插件只需在 plugin.json 里把已有工具映射成搜索/阅读；返回 JSON 采用约定结构：
 * - 搜索：`{"results":[{"title","url","snippet","source","published_at"}]}` 或直接数组；
 * - 阅读：`{"title","url","content","content_type"}`，也接受纯文本正文。
 *
 * 解析失败就是明确错误，绝不编造结果或来源。
 */
internal class PluginWebAdapter(
    private val plugin: InstalledPlugin,
    private val tools: List<AgentTool>,
    private val spec: PluginWebSpec
) : WebAccessAdapter {

    override val id: String = "plugin:${plugin.manifest.id}"
    override val displayName: String = plugin.manifest.name.ifBlank { plugin.manifest.id }

    override val priority: Int = spec.priority.coerceIn(0, 1_000)

    /**
     * 只有声明了 readUrlHosts 且匹配目标站点时才参与自动路由；
     * 未声明 hosts 的插件读取器必须由用户显式设为首选，避免劫持所有网页读取。
     */
    override fun canReadUrl(url: String): Boolean {
        val hosts = spec.readUrlHosts.map { it.trim().lowercase().trimEnd('.') }.filter { it.isNotEmpty() }
        if (hosts.isEmpty()) return false
        val host = runCatching { java.net.URI(url).host?.lowercase()?.trimEnd('.') }.getOrNull() ?: return false
        if (host.isBlank()) return false
        return hosts.any { pattern ->
            val normalized = pattern.removePrefix("*.").trimEnd('.')
            host == normalized || host.endsWith(".$normalized")
        }
    }

    override val capabilities: WebCapabilities = WebCapabilities(
        supportsSearch = spec.supportsSearch && spec.searchTool.isNotBlank(),
        supportsReadUrl = spec.supportsReadUrl && spec.readUrlTool.isNotBlank(),
        supportsPagination = spec.supportsPagination,
        // 宿主会把完整结果落库并给出 msg# 引用，因此能力恒为真。
        supportsResultReference = true,
        supportedContentTypes = spec.supportedContentTypes
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toSet(),
        maxResultSize = spec.maxResultSize.coerceIn(0, WebUrlSafety.MAX_TEXT_CHARS)
    )

    override suspend fun search(query: String, limit: Int): WebSearchResponse {
        val tool = findTool(spec.searchTool)
            ?: throw WebAccessException("插件 ${displayName} 未提供搜索工具")
        val args = buildJsonObject {
            put(spec.searchQueryParam.ifBlank { "query" }, query)
            spec.searchLimitParam.takeIf { it.isNotBlank() }?.let { put(it, limit) }
        }
        val result = invoke(tool, args, "搜索")
        val items = parseSearchItems(result)
        if (items.isEmpty() && result.isNotBlank()) {
            throw WebAccessException("插件搜索结果为空或缺少有效来源 URL")
        }
        return WebSearchResponse(
            query = query,
            items = items.take(limit),
            provider = displayName,
            truncated = items.size > limit
        )
    }

    override suspend fun readUrl(url: String, offset: Int, maxChars: Int): WebReadResponse {
        val tool = findTool(spec.readUrlTool)
            ?: throw WebAccessException("插件 ${displayName} 未提供 URL 阅读工具")
        // 纵深防御：宿主公共入口已校验，但插件自带 HTTP 客户端、可绕过内置 Fetcher，
        // 因此这里绝不再向插件传递未经校验的地址（file/localhost/内网等）。
        val safeUrl = WebUrlSafety.validate(url)
        val args = buildJsonObject {
            put(spec.readUrlParam.ifBlank { "url" }, safeUrl)
        }
        val raw = invoke(tool, args, "URL 阅读")
        val parsed = readPayload(raw)
        val cap = spec.maxResultSize.takeIf { it > 0 }?.coerceAtMost(WebUrlSafety.MAX_TEXT_CHARS)
            ?: WebUrlSafety.MAX_TEXT_CHARS
        val full = WebUrlSafety.slice(parsed.content, 0, cap)
        // 与内置读取器同一口径：正文按码点对齐，回报的 offset 也必须是实际起点。
        val start = WebUrlSafety.alignOffset(full, offset.coerceAtMost(full.length))
        return WebReadResponse(
            requestedUrl = safeUrl,
            // 插件自报的最终 URL 不可信：只有通过字面安全校验才可作为来源展示，
            // 否则回落到请求地址，避免把内网/非 http(s) 地址当作用户可见来源。
            finalUrl = WebUrlSafety.sanitizeReportedUrl(parsed.reportedUrl, safeUrl),
            title = parsed.title,
            contentType = parsed.contentType.ifBlank { "text/plain" },
            content = WebUrlSafety.slice(full, start, maxChars),
            offset = start,
            totalChars = full.length,
            provider = displayName,
            // 只能比较正文长度：拿整段 JSON 外壳和正文比，几乎必然「截断」，
            // 会让每次插件阅读都附上一条不成立的截断说明。
            truncated = parsed.content.length > full.length
        )
    }

    private fun findTool(rawName: String): AgentTool? {
        if (rawName.isBlank()) return null
        val name = pluginToolName(plugin.manifest.id, rawName, plugin.manifest.toolPrefix)
        return tools.firstOrNull { it.name == name }
    }

    private suspend fun invoke(tool: AgentTool, args: JsonObject, label: String): String {
        val result = tool.invoke(args)
        if (result.isError) {
            throw WebAccessException("插件${label}失败：${result.text.trim().take(MAX_ERROR_CHARS)}")
        }
        return result.text
    }

    private fun parseSearchItems(raw: String): List<WebSearchItem> {
        val root = parseJsonOrNull(raw) ?: throw WebAccessException("插件搜索结果不是 JSON 格式")
        val array = when (root) {
            is JsonArray -> root
            is JsonObject -> (root["results"] ?: root["items"] ?: root["data"]) as? JsonArray
            else -> null
        } ?: throw WebAccessException("插件搜索结果缺少 results 数组")
        return array.mapNotNull { element ->
            val item = element as? JsonObject ?: return@mapNotNull null
            val rawUrl = item.string("url") ?: item.string("link") ?: item.string("href") ?: return@mapNotNull null
            val safeUrl = runCatching { WebUrlSafety.validate(rawUrl) }.getOrNull() ?: return@mapNotNull null
            val snippet = item.string("snippet") ?: item.string("summary") ?: item.string("description").orEmpty()
            val source = item.string("source") ?: item.string("site_name") ?: hostOf(safeUrl)
            WebSearchItem(
                title = (item.string("title") ?: item.string("name")).orEmpty().ifBlank { safeUrl },
                url = safeUrl,
                snippet = snippet.take(MAX_SNIPPET_CHARS),
                source = source.take(MAX_SOURCE_CHARS),
                publishedAt = (item.string("published_at") ?: item.string("publishedAt")
                    ?: item.string("date") ?: item.string("time")).orEmpty()
            )
        }
    }

    private data class ReadPayload(
        val title: String,
        val content: String,
        val contentType: String,
        val reportedUrl: String
    )

    private fun readPayload(raw: String): ReadPayload {
        val root = parseJsonOrNull(raw) as? JsonObject ?: return ReadPayload("", raw.trim(), "text/plain", "")
        val content = root.string("content") ?: root.string("text") ?: root.string("body")
        if (content.isNullOrBlank()) return ReadPayload("", raw.trim(), "text/plain", "")
        return ReadPayload(
            title = (root.string("title") ?: "").trim(),
            content = content,
            contentType = (root.string("content_type") ?: root.string("contentType") ?: "text/plain").trim(),
            reportedUrl = (root.string("url") ?: root.string("final_url") ?: "").trim()
        )
    }

    private fun parseJsonOrNull(raw: String): JsonElement? {
        val text = raw.trim()
            .removePrefix("```json").removePrefix("```JSON").removePrefix("```")
            .removeSuffix("```")
            .trim()
        if (text.isEmpty() || (text.first() != '{' && text.first() != '[')) return null
        return runCatching { json.parseToJsonElement(text) }.getOrNull()
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun hostOf(url: String): String = runCatching { java.net.URI(url).host.orEmpty() }.getOrDefault("")

    companion object {
        private val json = WireJson.tolerant
        private const val MAX_ERROR_CHARS = 300
        private const val MAX_SNIPPET_CHARS = 300
        private const val MAX_SOURCE_CHARS = 120

        /** 从插件清单构建适配器；未声明 web 时返回空表。 */
        fun from(plugin: InstalledPlugin, tools: List<AgentTool>): List<WebAccessAdapter> {
            val spec = plugin.manifest.web?.takeIf { it.available } ?: return emptyList()
            return listOf(PluginWebAdapter(plugin, tools, spec))
        }
    }
}
