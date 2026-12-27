package com.mobileagent.agent.web

import com.mobileagent.model.WebCapabilities
import java.net.URLEncoder

/**
 * DuckDuckGo HTML 搜索适配器（1.23.35 整合修复 T05）。
 *
 * 从千问版吸收「真实搜索结果」能力，但只作为 TRAE [WebAccessAdapter] 的一个实现：
 * - 只声明 supportsSearch，不声明 read_url / 分页；
 * - 经统一 [WebPageFetcher] 抓取（复用 SafeDns、SSRF、逐跳重定向、超时和大小限制）；
 * - 搜索结果仍走统一 web_search 工具与 ToolOutputPolicy，不保留第二套搜索工具。
 *
 * 该适配器无需 Key；若后续安装插件搜索适配器，注册表会按 priority 选择插件。
 */
internal class DuckDuckGoWebAdapter(
    private val fetcher: WebPageFetcher = SafeHttpWebPageFetcher()
) : WebAccessAdapter {

    override val id: String = "builtin:duckduckgo"
    override val displayName: String = "DuckDuckGo 网页搜索"

    /** 通用搜索兜底；插件搜索适配器默认 priority=50，会优先被选中。 */
    override val priority: Int = 0

    /** 只提供搜索，不参与 URL 读取路由。 */
    override fun canReadUrl(url: String): Boolean = false

    override val capabilities: WebCapabilities = WebCapabilities(
        supportsSearch = true,
        supportsReadUrl = false,
        supportsPagination = false,
        supportsResultReference = true,
        supportedContentTypes = setOf("text/html"),
        maxResultSize = 0
    )

    override suspend fun search(query: String, limit: Int): WebSearchResponse {
        val keyword = query.trim()
        if (keyword.isEmpty()) throw WebAccessException("搜索关键词不能为空")
        val url = "https://html.duckduckgo.com/html/?q=" + URLEncoder.encode(keyword, "UTF-8")
        val page = try {
            fetcher.fetch(url)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: WebAccessException) {
            throw e
        } catch (e: Exception) {
            throw WebAccessException("搜索请求失败: ${e.message ?: e::class.simpleName}")
        }
        if (page.contentType.isNotBlank() && !page.contentType.contains("html", ignoreCase = true)) {
            throw WebAccessException("搜索后端返回了非 HTML 内容（${page.contentType}）")
        }
        val items = DuckDuckGoHtml.parse(page.body, limit)
        return WebSearchResponse(
            query = keyword,
            items = items,
            provider = displayName,
            truncated = items.size >= limit
        )
    }
}
