package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 提示词前缀缓存体检用例：覆盖日期 / 时间 / 日期时间 / UUID / 请求 ID / 模板变量六类易变内容。
 */
class PromptCacheLintTest {

    @Test
    fun `纯静态提示词零命中`() {
        val prompt = "你是一个乐于助人的助手，请用简体中文回答。\n先给结论，再给步骤。"
        assertTrue(PromptCacheLint.detect(prompt).isEmpty())
    }

    @Test
    fun `空串与空白文本零命中`() {
        assertTrue(PromptCacheLint.detect("").isEmpty())
        assertTrue(PromptCacheLint.detect("   \n\n  ").isEmpty())
    }

    @Test
    fun `ISO 日期命中 DATE`() {
        val issues = PromptCacheLint.detect("今天是 2026-12-19，请据此回答。")
        assertEquals(1, issues.size)
        val issue = issues[0]
        assertEquals(1, issue.line)
        assertEquals(PromptCacheLint.IssueKind.DATE, issue.kind)
        assertEquals("2026-12-19", issue.snippet)
    }

    @Test
    fun `时间命中 TIME`() {
        val issues = PromptCacheLint.detect("现在时间 09:05，请稍候。")
        assertEquals(1, issues.size)
        val issue = issues[0]
        assertEquals(1, issue.line)
        assertEquals(PromptCacheLint.IssueKind.TIME, issue.kind)
        assertEquals("09:05", issue.snippet)
    }

    @Test
    fun `日期时间连写只报 DATETIME 一条`() {
        val issues = PromptCacheLint.detect("生成于 2026-12-19 10:22:31，仅供参考。")
        assertEquals(1, issues.size)
        val issue = issues[0]
        assertEquals(PromptCacheLint.IssueKind.DATETIME, issue.kind)
        assertEquals("2026-12-19 10:22:31", issue.snippet)
    }

    @Test
    fun `ISO 带 T 的日期时间同样只报 DATETIME`() {
        val issues = PromptCacheLint.detect("时间戳 2026-12-19T10:22:31Z")
        assertEquals(1, issues.size)
        val issue = issues[0]
        assertEquals(PromptCacheLint.IssueKind.DATETIME, issue.kind)
        assertEquals("2026-12-19T10:22:31", issue.snippet)
    }

    @Test
    fun `UUID 命中`() {
        val issues = PromptCacheLint.detect("会话 550e8400-e29b-41d4-a716-446655440000 已就绪")
        assertEquals(1, issues.size)
        val issue = issues[0]
        assertEquals(PromptCacheLint.IssueKind.UUID, issue.kind)
        assertEquals("550e8400-e29b-41d4-a716-446655440000", issue.snippet)
    }

    @Test
    fun `req 前缀的请求 ID 命中`() {
        val issues = PromptCacheLint.detect("req-8f3a2b 本次请求编号")
        assertEquals(1, issues.size)
        val issue = issues[0]
        assertEquals(PromptCacheLint.IssueKind.REQUEST_ID, issue.kind)
        assertEquals("req-8f3a2b", issue.snippet)
    }

    @Test
    fun `显式 request id 大小写不敏感命中`() {
        val issues = PromptCacheLint.detect("Request-ID: 42")
        assertEquals(1, issues.size)
        assertEquals(PromptCacheLint.IssueKind.REQUEST_ID, issues[0].kind)
        assertEquals("Request-ID", issues[0].snippet)
    }

    @Test
    fun `模板变量 date 与 time 命中 VARIABLE`() {
        val issues = PromptCacheLint.detect("今天是 {{date}}\n现在是 {{time}}")
        assertEquals(2, issues.size)
        assertEquals(PromptCacheLint.IssueKind.VARIABLE, issues[0].kind)
        assertEquals("{{date}}", issues[0].snippet)
        assertEquals(1, issues[0].line)
        assertEquals(PromptCacheLint.IssueKind.VARIABLE, issues[1].kind)
        assertEquals("{{time}}", issues[1].snippet)
        assertEquals(2, issues[1].line)
    }

    @Test
    fun `model 与 assistant_name 变量不命中`() {
        val issues = PromptCacheLint.detect("当前模型 {{model}}，助手 {{assistant_name}}")
        assertTrue(issues.isEmpty())
    }

    @Test
    fun `多行各自报各自行号`() {
        val prompt = "第一行静态\n日期 2026-12-19\n第三行静态\n时间 10:22:31\n第五行静态"
        val issues = PromptCacheLint.detect(prompt)
        assertEquals(2, issues.size)
        assertEquals(2, issues[0].line)
        assertEquals(PromptCacheLint.IssueKind.DATE, issues[0].kind)
        assertEquals(4, issues[1].line)
        assertEquals(PromptCacheLint.IssueKind.TIME, issues[1].kind)
    }

    @Test
    fun `同一行同类只记一条`() {
        val issues = PromptCacheLint.detect("2026-12-19 与 2026-12-20 都是日期")
        assertEquals(1, issues.size)
        assertEquals(PromptCacheLint.IssueKind.DATE, issues[0].kind)
        assertEquals("2026-12-19", issues[0].snippet)
    }

    @Test
    fun `同一行的日期与时间分开出现各报一条`() {
        val issues = PromptCacheLint.detect("日期 2026-12-19，时间 10:22")
        assertEquals(2, issues.size)
        assertEquals(PromptCacheLint.IssueKind.DATE, issues[0].kind)
        assertEquals("2026-12-19", issues[0].snippet)
        assertEquals(PromptCacheLint.IssueKind.TIME, issues[1].kind)
        assertEquals("10:22", issues[1].snippet)
    }

    @Test
    fun `超长命中片段截断到 40 字符内`() {
        val longId = "req-" + "a".repeat(60)
        val issues = PromptCacheLint.detect(longId)
        assertEquals(1, issues.size)
        val snippet = issues[0].snippet
        assertEquals(40, snippet.length)
        assertTrue(snippet.endsWith("…"))
        assertTrue(longId.startsWith(snippet.dropLast(1)))
    }
}
