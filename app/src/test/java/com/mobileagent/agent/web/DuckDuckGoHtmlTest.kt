package com.mobileagent.agent.web

import com.mobileagent.model.WebCapabilities
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.23.35 整合修复 T05 / 测试 40–43：
 * DuckDuckGo 搜索后端作为 WebAccessAdapter 接入统一协议；解析真实 HTML，垃圾页面不伪造。
 */
class DuckDuckGoHtmlTest {

    private val fixture = """
        <div class="result__body">
          <h2 class="result__title"><a rel="nofollow" class="result__a"
            href="//duckduckgo.com/l/?uddg=https%3A%2F%2Freal.example%2Fpath&amp;rut=abc">真实<em>标题</em></a></h2>
          <a class="result__snippet" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Freal.example%2Fpath">这是<b>摘要</b>文本</a>
        </div>
        <div class="result__body">
          <h2 class="result__title"><a rel="nofollow" class="result__a" href="https://second.example/">第二标题</a></h2>
          <a class="result__snippet" href="https://second.example/">第二摘要</a>
        </div>
    """.trimIndent()

    @Test
    fun `解析 HTML 结果并还原真实 URL`() {
        val parsed = DuckDuckGoHtml.parse(fixture, 10)
        assertEquals(2, parsed.size)
        assertEquals("https://real.example/path", parsed[0].url)
        assertEquals("真实标题", parsed[0].title)
        assertEquals("这是摘要文本", parsed[0].snippet)
        assertEquals("real.example", parsed[0].source)
        assertEquals("https://second.example/", parsed[1].url)
        assertEquals("第二标题", parsed[1].title)
    }

    @Test
    fun `结果数量受 limit 限制`() {
        assertEquals(1, DuckDuckGoHtml.parse(fixture, 1).size)
        assertEquals(0, DuckDuckGoHtml.parse(fixture, 0).size)
    }

    @Test
    fun `垃圾 HTML 返回空结果不伪造`() {
        assertTrue(DuckDuckGoHtml.parse("", 5).isEmpty())
        assertTrue(DuckDuckGoHtml.parse("<html>没有结果</html>", 5).isEmpty())
        assertTrue(DuckDuckGoHtml.parse("<div class=result__body><a class=result__a>bad</a></div>", 5).isEmpty())
    }

    // ---- R-07：解析不得依赖回溯正则 ----

    @Test
    fun `未闭合锚点不会耗尽解析时间`() {
        // 旧 ANCHOR 正则 `(?is)<a\b[^>]*>.*?</a>` 在这里每个 `<a` 都会向后扫到文末，O(n²)。
        val html = "<a".repeat(64 * 1024) // 128KB
        val started = System.nanoTime()
        val parsed = DuckDuckGoHtml.parse(html, 10)
        val ms = (System.nanoTime() - started) / 1_000_000
        assertTrue("不应构造结果", parsed.isEmpty())
        assertTrue("线性扫描应在毫秒级完成，实际 ${ms}ms", ms < 1_500)
    }

    @Test
    fun `未闭合结果块不会耗尽解析时间`() {
        val html = "<div class=\"result__body\">".repeat(8 * 1024) // 约 200KB
        val started = System.nanoTime()
        val parsed = DuckDuckGoHtml.parse(html, 10)
        val ms = (System.nanoTime() - started) / 1_000_000
        assertTrue("块内没有锚点，不应构造结果", parsed.isEmpty())
        assertTrue("线性扫描应在毫秒级完成，实际 ${ms}ms", ms < 1_500)
    }

    @Test
    fun `未闭合锚点不影响后续结果`() {
        // 不能按「未闭合就吞到文末」处理：一个畸形标签会让后面所有结果消失。
        val html = """
            <div class="result__body">
              <a class="result__a" href="https://a.example/">第一</a>
              <a class="result__snippet">未闭合的摘要
            </div>
            <div class="result__body">
              <a class="result__a" href="https://b.example/">第二</a>
            </div>
        """.trimIndent()
        val parsed = DuckDuckGoHtml.parse(html, 10)
        assertTrue("第一块标题完整，应解析出来", parsed.any { it.url == "https://a.example/" })
        assertTrue("第二块不应被前一个畸形标签吞掉", parsed.any { it.url == "https://b.example/" })
    }

    @Test
    fun `abbr 不会被当成锚点`() {
        val html = """<div class="result__body"><abbr class="result__a" data-href="https://x.example/">X</abbr></div>"""
        assertTrue("标签名必须按边界匹配", DuckDuckGoHtml.parse(html, 5).isEmpty())
    }

    @Test
    fun `内网与非 http 来源被丢弃`() {
        val html = """
            <div class="result__body">
              <a class="result__a" href="http://127.0.0.1/admin">内网</a>
              <a class="result__snippet">bad</a>
            </div>
            <div class="result__body">
              <a class="result__a" href="file:///etc/passwd">文件</a>
            </div>
            <div class="result__body">
              <a class="result__a" href="https://ok.example/x">正常</a>
            </div>
        """.trimIndent()
        val parsed = DuckDuckGoHtml.parse(html, 10)
        assertEquals(1, parsed.size)
        assertEquals("https://ok.example/x", parsed[0].url)
    }

    @Test
    fun `适配器只声明搜索能力`() {
        val adapter = DuckDuckGoWebAdapter()
        assertTrue(adapter.capabilities.supportsSearch)
        assertFalse(adapter.capabilities.supportsReadUrl)
        assertFalse(adapter.canReadUrl("https://example.com/"))
        assertEquals(0, adapter.priority)
    }

    private class FakeFetcher(
        private val response: WebPageResponse
    ) : WebPageFetcher {
        var calls = 0
        override suspend fun fetch(url: String): WebPageResponse {
            calls++
            return response
        }
    }

    @Test
    fun `适配器通过统一抓取器返回来源 URL`() = runBlocking {
        val fetcher = FakeFetcher(
            WebPageResponse(
                finalUrl = "https://html.duckduckgo.com/html/?q=x",
                statusCode = 200,
                contentType = "text/html",
                body = fixture,
                truncated = false
            )
        )
        val adapter = DuckDuckGoWebAdapter(fetcher)
        val result = adapter.search("测试", 5)
        assertEquals(2, result.items.size)
        assertEquals("https://real.example/path", result.items[0].url)
        assertEquals("DuckDuckGo 网页搜索", result.provider)
        assertTrue(fetcher.calls == 1)
    }

    @Test
    fun `非 HTML 响应明确报错`() {
        val adapter = DuckDuckGoWebAdapter(
            FakeFetcher(
                WebPageResponse(
                    finalUrl = "https://html.duckduckgo.com/html/?q=x",
                    statusCode = 200,
                    contentType = "application/json",
                    body = "{}",
                    truncated = false
                )
            )
        )
        assertThrows(WebAccessException::class.java) {
            runBlocking { adapter.search("x", 5) }
        }
    }

    @Test
    fun `能力声明只含搜索`() {
        val caps = DuckDuckGoWebAdapter().capabilities
        assertEquals(
            WebCapabilities(
                supportsSearch = true,
                supportsReadUrl = false,
                supportsPagination = false,
                supportsResultReference = true,
                supportedContentTypes = setOf("text/html"),
                maxResultSize = 0
            ),
            caps
        )
    }
}
