package com.mobileagent.agent.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * HTML 正文提取的契约与耗时边界。
 *
 * 网页是不可信输入：解析必须是线性扫描。旧实现用四条正则（未闭合的 `<a`、`<script>`、
 * `<title>`、`<!--` 都会让 `.*?` 反复回溯），256KB 构造文本分别耗时 88s / 4.3s / 32s / 31s，
 * 2MB 响应足以把读取线程挂住十几分钟——这不是理论问题，是可通过一个 URL 触发的拒绝服务。
 */
class HtmlTextTest {

    @Test
    fun `提取标题与正文并移除脚本样式`() {
        val html = """
            <html><head><title> T &amp; C </title><style>p{color:red}</style></head>
            <body><h1>标题</h1><p>第一段</p><ul><li>甲</li><li>乙</li></ul>
            <script>alert('x')</script></body></html>
        """.trimIndent()
        val out = HtmlText.extract(html, "text/html")
        assertEquals("T & C", out.title)
        assertTrue(out.text.contains("标题"))
        assertTrue(out.text.contains("第一段"))
        assertTrue(out.text.contains("- 甲"))
        assertTrue(out.text.contains("- 乙"))
        assertFalse("脚本正文不得进入正文", out.text.contains("alert"))
        assertFalse("样式表不得进入正文", out.text.contains("color:red"))
    }

    @Test
    fun `纯文本不做标签清洗`() {
        val out = HtmlText.extract("a < b\nc", "text/plain")
        assertEquals("", out.title)
        assertEquals("a < b\nc", out.text)
    }

    @Test
    fun `注释内容不进入正文`() {
        val out = HtmlText.extract("<p>前</p><!-- 秘密 --><p>后</p>", "text/html")
        assertFalse(out.text.contains("秘密"))
        assertTrue(out.text.contains("前"))
        assertTrue(out.text.contains("后"))
    }

    @Test
    fun `未闭合标签不会耗尽解析时间`() {
        // 512KB 未闭合标签：旧正则实现需要数分钟，线性扫描应在百毫秒级完成。
        val html = "<a".repeat(256 * 1024)
        val started = System.nanoTime()
        val out = HtmlText.extract(html, "text/html")
        val ms = (System.nanoTime() - started) / 1_000_000
        assertTrue("未闭合标签应保留为文本", out.text.isNotEmpty())
        assertTrue("线性扫描应在毫秒级完成，实际 ${ms}ms", ms < 1_500)
    }

    @Test
    fun `未闭合隐藏块不会耗尽解析时间`() {
        val html = "<script>".repeat(16 * 1024) // 128KB
        val started = System.nanoTime()
        HtmlText.extract(html, "text/html")
        val ms = (System.nanoTime() - started) / 1_000_000
        assertTrue("未闭合 script 应按「隐藏到文末」处理，实际 ${ms}ms", ms < 1_500)
    }

    @Test
    fun `未闭合标题与注释不会耗尽解析时间`() {
        val started = System.nanoTime()
        HtmlText.extract("<title>".repeat(16 * 1024), "text/html") // 112KB
        HtmlText.extract("<!--".repeat(32 * 1024), "text/html") // 128KB
        val ms = (System.nanoTime() - started) / 1_000_000
        assertTrue("未闭合 title/注释应按「取不到/隐藏到文末」处理，实际 ${ms}ms", ms < 1_500)
    }

    @Test
    fun `未闭合脚本会把后续正文一起隐藏`() {
        // 浏览器行为：未闭合的 <script> 一直吃到文末，后面的可见文字属于脚本内容。
        val out = HtmlText.extract("<p>前</p><script>var x='<p>假正文</p>", "text/html")
        assertTrue(out.text.contains("前"))
        assertFalse(out.text.contains("假正文"))
    }

    @Test
    fun `省略 head 闭合标签时仍能读到正文`() {
        // HTML5 允许省略 </head>：不能把 <body> 之后的正文一起当头部丢掉。
        val out = HtmlText.extract("<html><head><title>T</title><body><p>正文</p></body></html>", "text/html")
        assertEquals("T", out.title)
        assertTrue("正文不应被 head 隐藏块吃掉：${out.text}", out.text.contains("正文"))
    }

    @Test
    fun `正文超过上限时标记截断而不是静默丢弃`() {
        val body = "字".repeat(WebUrlSafety.MAX_TEXT_CHARS + 10)
        val out = HtmlText.extract("<p>$body</p>", "text/html")
        assertEquals(WebUrlSafety.MAX_TEXT_CHARS, out.text.length)
        assertTrue("超过 20 万字符必须回报截断，否则分页会假装已到末尾", out.truncated)
    }

    @Test
    fun `正文未超上限时不标记截断`() {
        val out = HtmlText.extract("<p>短正文</p>", "text/html")
        assertFalse(out.truncated)
    }

    @Test
    fun `搜索结果片段的行内标签必须紧贴拼接`() {
        // `真实<em>标题</em>` 若按「标签变空格」处理会得到「真实 标题」：中文被拆开、
        // 高亮处多出空格。这是 R-07 换掉正则后必须保住的旧行为。
        assertEquals("真实标题", HtmlText.inlineTextTight("真实<em>标题</em>"))
        assertEquals("这是摘要文本", HtmlText.inlineTextTight("这是<b>摘要</b>文本"))
        // 原有空白仍要折叠，不能因为紧贴就把排版空格也留下
        assertEquals("a b", HtmlText.inlineTextTight("a  \n b"))
    }
}
