package com.mobileagent.agent.web

import java.net.URI
import java.net.URLDecoder

/**
 * DuckDuckGo HTML 结果页解析（1.23.35 整合修复 T05 / R-07）。
 *
 * 只提取页面里真实存在的标题 / URL / 摘要：
 * - `result__a` 的 href 若是 `//duckduckgo.com/l/?uddg=...`，还原为真实来源 URL；
 * - 标题/摘要剥标签并解码实体；
 * - 解析不到就返回空，绝不构造结果或来源。
 *
 * **不使用回溯型正则**：`(?is)<a\b[^>]*>.*?</a>` 在未闭合的 `<a` 上会退化成 O(n²)，
 * 与 `HtmlText` 修过的是同一类问题；`<[^>]+>` 与按 class 切块的 `[^>]*` 也一样。
 * 这里改为单次线性扫描（标签定位 + 有界属性解析），最坏情况只过一遍字符。
 * 保留的三条正则只作用于**单个标签或单个 URL**，长度有界，不存在跨段回溯。
 *
 * 纯函数，JVM 可测；网络抓取由 [DuckDuckGoWebAdapter] 通过统一 [WebPageFetcher] 完成。
 */
internal object DuckDuckGoHtml {

    /** 只在单个开标签内匹配双引号或单引号属性，不跨引号，无回溯风险。 */
    private val HREF = Regex("(?is)href\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)')")
    private val CLASS_ATTR = Regex("(?is)(?<![\\w-])class\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)')")
    private val UDDG = Regex("[?&]uddg=([^&]+)")

    /** 一个 `<a …>…</a>` 的区间；[tagEnd] 是开标签结束后，[end] 是 `</a>` 结束后。 */
    private class Anchor(val start: Int, val tagEnd: Int, val end: Int)

    fun parse(html: String, limit: Int): List<WebSearchItem> {
        if (html.isBlank() || limit <= 0) return emptyList()
        // 优先按结果块解析，避免「某条没有摘要」导致后续摘要整体错位。
        val blocks = splitByResultBody(html)
        val anchors = findAnchors(html)
        val items = if (blocks.isNotEmpty()) {
            // 结构变化导致块内解析不到结果时，退回按锚点顺序解析（仍只取真实 URL）。
            blocks.mapNotNull { parseBlock(it) }.ifEmpty { itemsByAnchorOrder(html, anchors) }
        } else {
            itemsByAnchorOrder(html, anchors)
        }
        return items.distinctBy { it.url }.take(limit)
    }

    private fun parseBlock(block: String): WebSearchItem? {
        val anchors = findAnchors(block)
        val titleAnchor = anchors.firstOrNull {
            hasClass(tagText(block, it), "result__a")
        } ?: return null
        val snippetAnchor = anchors.firstOrNull {
            hasClass(tagText(block, it), "result__snippet")
        }
        val url = hrefOf(block, titleAnchor)?.let(::decodeRedirectUrl) ?: return null
        return buildItem(
            url = url,
            title = innerTextOf(block, titleAnchor),
            snippet = snippetAnchor?.let { innerTextOf(block, it) }.orEmpty()
        )
    }

    private fun itemsByAnchorOrder(html: String, anchors: List<Anchor>): List<WebSearchItem> {
        val titles = mutableListOf<Pair<String, String>>()
        val snippets = mutableListOf<String>()
        anchors.forEach { anchor ->
            val tag = tagText(html, anchor)
            when {
                hasClass(tag, "result__a") -> {
                    val url = hrefOf(html, anchor)?.let(::decodeRedirectUrl) ?: return@forEach
                    titles += url to innerTextOf(html, anchor)
                }

                hasClass(tag, "result__snippet") -> {
                    snippets += innerTextOf(html, anchor)
                }
            }
        }
        return titles.mapIndexedNotNull { index, (url, title) ->
            buildItem(url, title, snippets.getOrElse(index) { "" })
        }
    }

    private fun buildItem(url: String, title: String, snippet: String): WebSearchItem? {
        val safeUrl = runCatching { WebUrlSafety.validate(url) }.getOrNull() ?: return null
        val host = runCatching { URI(safeUrl).host.orEmpty() }.getOrDefault("")
        if (host.isBlank()) return null
        return WebSearchItem(
            title = title.ifBlank { safeUrl },
            url = safeUrl,
            snippet = snippet,
            source = host
        )
    }

    // ---------- 线性扫描 ----------

    private fun tagText(s: String, anchor: Anchor): String = s.substring(anchor.start, anchor.tagEnd)

    private fun hrefOf(s: String, anchor: Anchor): String? {
        val m = HREF.find(tagText(s, anchor)) ?: return null
        val raw = m.groupValues[1].ifEmpty { m.groupValues[2] }
        return HtmlText.decodeEntities(raw)
    }

    /** 锚点内部文本：从开标签之后到 `</a>` 结束，行内标签紧贴拼接（不能拆开中文标题）。 */
    private fun innerTextOf(s: String, anchor: Anchor): String =
        HtmlText.inlineTextTight(s.substring(anchor.tagEnd, anchor.end))

    /**
     * 找出全部完整锚点。
     *
     * 未闭合的 `<a` 直接跳过（不吞到文末）：旧正则 `.*?</a>` 同样匹配不到它，
     * 若这里按「吞掉剩余全文」处理，一个畸形标签会让后面所有结果消失。
     */
    private fun findAnchors(html: String): List<Anchor> {
        val out = ArrayList<Anchor>()
        var i = 0
        while (i < html.length) {
            val at = indexOfOpenTag(html, "a", i)
            if (at < 0) break
            val tagEnd = endOfTag(html, at)
            if (tagEnd < 0) {
                // 不是完整标签（`<a ` 后面紧跟另一个 `<`）：跳过这个 `<` 继续找下一个。
                // 这里若 break，一个畸形标签就会让后面所有真实结果消失。
                i = at + 1
                continue
            }
            val close = indexOfCloseTag(html, "a", tagEnd)
            if (close < 0) {
                // 剩余文档里不存在任何 `</a`，后续锚点同样不可能闭合，继续扫只是重复同一段文本。
                break
            }
            val end = endOfTag(html, close)
            if (end < 0) {
                // `</a` 后面没有 `>`（如 `</a</a>`）：跳过这段闭合标记，从下一个位置继续。
                i = close + 2
                continue
            }
            out += Anchor(at, tagEnd, end)
            i = end
        }
        return out
    }

    /** 按 `class="…result__body…"` 的 div 切块，语义等同原先的正则 split + drop(1)。 */
    private fun splitByResultBody(html: String): List<String> {
        val cuts = ArrayList<Int>()
        var i = 0
        while (i < html.length) {
            val at = indexOfOpenTag(html, "div", i)
            if (at < 0) break
            val tagEnd = endOfTag(html, at)
            if (tagEnd < 0) {
                // 同上：畸形 `<div ` 不能成为切块终点，跳过它继续扫描。
                i = at + 1
                continue
            }
            if (hasClass(html.substring(at, tagEnd), "result__body")) cuts += tagEnd
            i = tagEnd
        }
        if (cuts.isEmpty()) return emptyList()
        return cuts.mapIndexed { index, start ->
            val end = cuts.getOrNull(index + 1) ?: html.length
            html.substring(start, end)
        }
    }

    private fun hasClass(tag: String, marker: String): Boolean {
        val m = CLASS_ATTR.find(tag) ?: return false
        val cls = m.groupValues[1].ifEmpty { m.groupValues[2] }
        return cls.contains(marker, ignoreCase = true)
    }

    /**
     * 找 `<name` 开标签位置；名称后必须是边界（空白 / `>` / `/`），
     * 否则 `<abbr>` 会被当成 `<a`。
     */
    private fun indexOfOpenTag(s: String, name: String, from: Int): Int {
        var i = from
        while (true) {
            val at = s.indexOf('<', i)
            if (at < 0) return -1
            val nameStart = at + 1
            val after = nameStart + name.length
            if (after <= s.length &&
                s.regionMatches(nameStart, name, 0, name.length, ignoreCase = true) &&
                (after >= s.length || s[after].isWhitespace() || s[after] == '>' || s[after] == '/')
            ) {
                return at
            }
            i = at + 1
        }
    }

    /** 找 `</name` 位置（允许 `</a >` 这类写法）。 */
    private fun indexOfCloseTag(s: String, name: String, from: Int): Int {
        var i = from
        while (true) {
            val at = s.indexOf("</", i)
            if (at < 0) return -1
            val nameStart = at + 2
            val after = nameStart + name.length
            if (after <= s.length &&
                s.regionMatches(nameStart, name, 0, name.length, ignoreCase = true) &&
                (after >= s.length || s[after].isWhitespace() || s[after] == '>')
            ) {
                return at
            }
            i = at + 2
        }
    }

    /**
     * 标签结束位置（`>` 之后）；返回 -1 表示不是完整标签。
     *
     * 遇到下一个 `<` 立即放弃：否则每个 `<` 都会一路扫到文末，退化成 O(n²)。
     */
    private fun endOfTag(s: String, at: Int): Int {
        var i = at + 1
        while (i < s.length) {
            when (s[i]) {
                '>' -> return i + 1
                '<' -> return -1
                else -> i++
            }
        }
        return -1
    }

    /**
     * 还原 DDG 重定向链接：
     * - `//duckduckgo.com/l/?uddg=<encoded>` → 解码后的真实 URL；
     * - 已经是 http(s) → 原样；
     * - 其他（javascript/file/相对路径）→ null，调用方丢弃。
     */
    fun decodeRedirectUrl(href: String): String? {
        val raw = HtmlText.decodeEntities(href).trim()
        if (raw.isEmpty()) return null
        val encoded = UDDG.find(raw)?.groupValues?.get(1)
        val decoded = if (encoded != null) {
            runCatching { URLDecoder.decode(encoded, "UTF-8") }.getOrNull() ?: return null
        } else {
            raw
        }
        val normalized = when {
            decoded.startsWith("//") -> "https:$decoded"
            decoded.startsWith("http://", ignoreCase = true) -> decoded
            decoded.startsWith("https://", ignoreCase = true) -> decoded
            else -> return null
        }
        return runCatching { WebUrlSafety.validate(normalized) }.getOrNull()
    }
}
