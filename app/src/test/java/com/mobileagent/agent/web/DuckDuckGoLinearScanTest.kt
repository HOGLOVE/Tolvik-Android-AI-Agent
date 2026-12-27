package com.mobileagent.agent.web

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R7 审查：未闭合锚点不得退化成 O(n²)。
 *
 * `findAnchors` 在找不到 `</a>` 时 `i = tagEnd; continue`，于是每个 `<a` 都会把
 * 剩余全文重新扫一遍。R5 只修了正则回溯（F-14），这条同源的二次扫描漏了：
 * 输入是搜索结果页，一个畸形标签就能让 `web_search` 卡住。
 */
class DuckDuckGoLinearScanTest {

    @Test(timeout = 15_000)
    fun `大量未闭合锚点不得卡住解析`() {
        // 完整开标签但没有对应 `</a>`：修复前每个锚点都会把剩余全文重扫一遍。
        // 这里只保证「有界时间内返回空结果」，不写毫秒阈值，避免依赖机器速度。
        val html = "<a>".repeat(40_000)
        val items = DuckDuckGoHtml.parse(html, 10)
        assertTrue("畸形页面不应产出结果", items.isEmpty())
    }

    @Test
    fun `未闭合锚点之后的完整结果仍要能解析`() {
        val html = "<a " + "<a class=\"result__a\" href=\"https://example.com/a\">标题A</a>"
        val items = DuckDuckGoHtml.parse(html, 10)
        assertTrue("跳过畸形标签后应继续解析后续结果", items.any { it.url == "https://example.com/a" })
    }
}
