package com.mobileagent.browser

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 语义树渲染（1.21.24）的纯 JVM 用例。
 *
 * 关键约束：文本型字段一律双引号包裹（name/value/href 常含冒号，裸写会让模型断错键），
 * 超预算时按元素粒度截断并明确告诉模型「还有更多」——这两点都得有测试锁住。
 */
class BrowserSnapshotTest {

    @Test
    fun rendersPageHeaderAndElements() {
        val payload = """
            {"url":"https://example.com/a","title":"Example","truncated":false,
             "elements":[{"ref":"a1","role":"button","name":"登录: 手机号","value":"","href":""},
                         {"ref":"a2","role":"link","name":"文档","value":"","href":"https://example.com/doc"}]}
        """.trimIndent()

        val out = BrowserSnapshot.render(payload)

        assertTrue(out.contains("page:"))
        assertTrue(out.contains("url: \"https://example.com/a\""))
        assertTrue(out.contains("title: \"Example\""))
        assertTrue(out.contains("elements: 2"))
        assertTrue(out.contains("ref: a1"))
        assertTrue(out.contains("role: button"))
        assertTrue(out.contains("name: \"登录: 手机号\""))
        assertTrue(out.contains("href: \"https://example.com/doc\""))
    }

    @Test
    fun fallsBackToEngineRecordedUrlWhenPayloadLacksIt() {
        val out = BrowserSnapshot.render(
            """{"elements":[{"ref":"a1","role":"button","name":"ok"}]}""",
            fallbackUrl = "https://fallback.example/",
            fallbackTitle = "Fallback"
        )
        assertTrue(out.contains("url: \"https://fallback.example/\""))
        assertTrue(out.contains("title: \"Fallback\""))
    }

    @Test
    fun unparsablePayloadTellsModelWhy() {
        val out = BrowserSnapshot.render("<html>not json</html>", fallbackUrl = "https://x.example/")
        assertTrue(out.contains("页面解析失败"))
        assertTrue(out.contains("https://x.example/"))
    }

    @Test
    fun emptyElementsExplained() {
        val out = BrowserSnapshot.render("""{"url":"https://e.example/","title":"E","elements":[]}""")
        assertTrue(out.contains("没有可交互元素"))
    }

    @Test
    fun budgetTruncationSaysThereIsMore() {
        val items = (1..40).joinToString(",") {
            """{"ref":"a$it","role":"button","name":"按钮编号$it","value":"","href":""}"""
        }
        val payload = """{"url":"https://e.example/","title":"E","elements":[$items]}"""

        val out = BrowserSnapshot.render(payload, maxChars = 300)

        assertTrue(out.contains("已截断"))
        assertTrue(out.contains("共 40 个元素"))
        // 预算 300 只可能列前几个，不能把 40 个全列出来
        assertTrue(out.lines().size < 40)
    }

    @Test
    fun jsTruncationFlagSurfaced() {
        val out = BrowserSnapshot.render(
            """{"url":"https://e.example/","title":"E","truncated":true,
                "elements":[{"ref":"a1","role":"button","name":"ok"}]}"""
        )
        assertTrue(out.contains("truncated: true"))
    }

    @Test
    fun quoteEscapesBackslashAndQuote() {
        val out = BrowserSnapshot.render(
            """{"url":"https://e.example/","title":"E",
                "elements":[{"ref":"a1","role":"button","name":"say \"hi\" \\ ok"}]}"""
        )
        assertTrue(out.contains("""name: "say \"hi\" \\ ok""""))
    }
}
