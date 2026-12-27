package com.mobileagent.agent.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchToolTest {

    @Test
    fun matchesPlainText() {
        val matcher = QueryMatcher("foo", regex = false)

        assertTrue(matcher.matches("a foobar b"))
        assertFalse(matcher.matches("bar"))
    }

    @Test
    fun matchesRegularExpression() {
        val matcher = QueryMatcher("f.o\\d", regex = true)

        assertTrue(matcher.matches("foo1"))
        assertFalse(matcher.matches("fooX"))
    }

    @Test
    fun invalidRegexIsRejected() {
        assertTrue(runCatching { QueryMatcher("(", regex = true) }.isFailure)
    }

    @Test
    fun collectsHitsWithLineNumbers() {
        val hits = mutableListOf<String>()

        collectLineHits("a.txt", "one\ntwo\nthree", QueryMatcher("two", false), hits, 10)

        assertEquals(listOf("a.txt:2: two"), hits)
    }

    @Test
    fun respectsResultLimit() {
        val hits = mutableListOf<String>()

        collectLineHits("a.txt", "x\nx\nx\nx", QueryMatcher("x", false), hits, 2)

        assertEquals(2, hits.size)
    }

    @Test
    fun trimsLongHitLines() {
        val hits = mutableListOf<String>()
        val long = "match" + "y".repeat(500)

        collectLineHits("a.txt", long, QueryMatcher("match", false), hits, 10)

        assertEquals(1, hits.size)
        assertTrue(hits[0].length < 260)
    }

    // ---- B3：超限必须只在「真存在第 N+1 条」时才提示 ----

    @Test
    fun exactlyLimitHitsDoesNotClaimMore() {
        val hits = (1..3).map { "a.txt:$it: x" }

        val out = formatSearchResult("x", hits, limit = 3)

        assertTrue("恰好 N 条不该吓模型去重搜：$out", out.startsWith("共 3 条 命中"))
        assertFalse("恰好 N 条不得出现超限提示：$out", out.contains("可能还有更多"))
    }

    @Test
    fun probeHitReportsPossiblyMore() {
        // 探测到第 N+1 条：真实命中数比 limit 多
        val hits = (1..4).map { "a.txt:$it: x" }

        val out = formatSearchResult("x", hits, limit = 3)

        assertTrue("应报「3 条（已截断）」：$out", out.startsWith("共 3 条（已截断） 命中"))
        assertTrue("应提示可能还有更多：$out", out.contains("可能还有更多"))
        assertEquals("正文只给 limit 条，第 4 条不泄漏", 3, out.lines().count { it.startsWith("a.txt:") })
    }

    @Test
    fun probeWorksWithinSingleFile() {
        // 同一文件内命中数超过 limit：调用点必须传 probeLimit(=limit+1)，
        // 否则 collectLineHits 在 limit 处就 return，hasMore 恒 false，永远报不出「还有更多」。
        val hits = mutableListOf<String>()
        val content = (1..4).joinToString("\n") { "x$it" }
        val limit = 3

        collectLineHits("a.txt", content, QueryMatcher("x", false), hits, limit + 1)

        assertEquals("必须多探一条才可能知道还有更多", 4, hits.size)
        assertTrue("探到 N+1 条后 formatSearchResult 才敢报超限",
            formatSearchResult("x", hits, limit).contains("可能还有更多"))
    }

    @Test
    fun noHitsMentionsSkippedOversize() {
        val out = formatSearchResult("zzz", emptyList(), limit = 3, skippedOversize = 2)

        assertEquals("未找到匹配：zzz（跳过 2 个超大文件）", out)
    }

    @Test
    fun caseInsensitiveMatcherMatchesBothCases() {
        val matcher = QueryMatcher("foo", regex = false, caseSensitive = false)
        assertTrue(matcher.matches("FOO bar"))
        assertTrue(matcher.matches("foo bar"))
    }

    @Test
    fun collectLineHitsIncludesContextLines() {
        val hits = mutableListOf<String>()
        val content = "l1\nl2\ntarget\nl4\nl5"
        collectLineHits("a.kt", content, QueryMatcher("target", false), hits, limit = 10, contextLines = 1)
        assertEquals(1, hits.size)
        assertTrue(hits[0].contains("a.kt:3: target"))
        assertTrue(hits[0].contains("2| l2"))
        assertTrue(hits[0].contains("4| l4"))
    }
}
