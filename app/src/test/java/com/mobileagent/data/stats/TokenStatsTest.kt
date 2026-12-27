package com.mobileagent.data.stats

import com.mobileagent.model.TokenStatEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

class TokenStatsTest {

    private val utc: TimeZone = TimeZone.getTimeZone("UTC")

    private fun row(
        at: Long,
        provider: String = "Deepseek",
        model: String = "deepseek-flash",
        prompt: Int = 100,
        completion: Int = 20,
        cached: Int = 50,
        retries: Int = 0,
        ok: Boolean = true
    ) = TokenStatEntity(
        createdAt = at,
        providerId = "deepseek",
        providerName = provider,
        model = model,
        promptTokens = prompt,
        completionTokens = completion,
        cachedTokens = cached,
        retries = retries,
        ok = ok
    )

    @Test
    fun rangeStartUsesLocalMidnight() {
        // 2026-10-15 10:30 UTC
        val now = 1_795_000_200_000
        val todayStart = TokenStats.dayStart(now, utc)

        assertEquals(todayStart, TokenStats.rangeStart(StatsRange.TODAY, now, utc))
        assertEquals(todayStart - 6 * DAY, TokenStats.rangeStart(StatsRange.WEEK, now, utc))
        assertEquals(todayStart - 29 * DAY, TokenStats.rangeStart(StatsRange.MONTH, now, utc))
        assertEquals(0L, TokenStats.rangeStart(StatsRange.ALL, now, utc))
    }

    /**
     * 「按当前范围删除」的 since 值：必须与查询用的 rangeStart 同源
     * （否则删的范围和看的范围会错位），且 ALL 必须是 0 —— 配合 `createdAt >= 0`
     * 才等于删整表。
     */
    @Test
    fun rangeDeleteSinceMatchesQueryWindow() {
        val now = 1_795_000_200_000

        assertEquals(
            TokenStats.rangeStart(StatsRange.TODAY, now, utc),
            TokenStats.rangeDeleteSince(StatsRange.TODAY, now, utc)
        )
        assertEquals(
            TokenStats.rangeStart(StatsRange.WEEK, now, utc),
            TokenStats.rangeDeleteSince(StatsRange.WEEK, now, utc)
        )
        assertEquals(
            TokenStats.rangeStart(StatsRange.MONTH, now, utc),
            TokenStats.rangeDeleteSince(StatsRange.MONTH, now, utc)
        )
        assertEquals(0L, TokenStats.rangeDeleteSince(StatsRange.ALL, now, utc))
    }

    /**
     * since 只算一次：同一个 now 连续两次取值必须一致（这条若退化成各算一次
     * System.currentTimeMillis()，边界上新写入的行会被删掉却仍显示）。
     */
    @Test
    fun rangeDeleteSinceIsStableForSameNow() {
        val now = 1_795_000_200_000
        assertEquals(
            TokenStats.rangeDeleteSince(StatsRange.TODAY, now, utc),
            TokenStats.rangeDeleteSince(StatsRange.TODAY, now, utc)
        )
    }

    @Test
    fun summarizesTokensAndRates() {
        val rows = listOf(
            row(0, prompt = 100, completion = 20, cached = 80, retries = 1),
            row(0, prompt = 100, completion = 0, cached = 20, ok = false)
        )

        val summary = TokenStats.summarize(rows)

        assertEquals(200L, summary.promptTokens)
        assertEquals(20L, summary.completionTokens)
        assertEquals(220L, summary.totalTokens)
        assertEquals(100L, summary.cachedTokens)
        assertEquals(2, summary.requests)
        assertEquals(1, summary.retries)
        assertEquals(1, summary.failedCount)
        assertEquals(0.5f, summary.successRate)
        assertEquals(0.5f, summary.cacheHitRate)
    }

    @Test
    fun groupStatIncludesCachedTokensAndCacheHitRate() {
        val rows = listOf(
            row(0, prompt = 100, completion = 20, cached = 75),
            row(0, prompt = 100, completion = 10, cached = 25)
        )
        val byModel = TokenStats.groupByModel(rows)
        assertEquals(1, byModel.size)
        assertEquals(100L, byModel.first().cachedTokens)
        assertEquals(0.5f, byModel.first().cacheHitRate)
    }

    @Test
    fun seriesBucketsTodayByHour() {
        val now = 1_795_000_200_000
        val todayStart = TokenStats.dayStart(now, utc)
        val rows = listOf(
            row(todayStart + 3, prompt = 10),
            row(todayStart + HOUR + 5, prompt = 20),
            row(todayStart - DAY, prompt = 999)
        )

        val points = TokenStats.series(rows, StatsRange.TODAY, now, utc)

        assertEquals(24, points.size)
        assertEquals(10L, points[0].promptTokens)
        assertEquals(20L, points[1].promptTokens)
        assertEquals(0L, points[23].promptTokens)
    }

    @Test
    fun seriesBucketsWeekByDay() {
        val now = 1_795_000_200_000
        val rows = listOf(row(TokenStats.dayStart(now, utc) + 10, prompt = 7))

        val points = TokenStats.series(rows, StatsRange.WEEK, now, utc)

        assertEquals(7, points.size)
        assertEquals(7L, points.last().promptTokens)
    }

    @Test
    fun groupsByProviderAndModelDescending() {
        val rows = listOf(
            row(0, provider = "A", model = "m1", prompt = 10),
            row(0, provider = "A", model = "m2", prompt = 300),
            row(0, provider = "B", model = "m1", prompt = 100)
        )

        val providers = TokenStats.groupByProvider(rows)
        assertEquals(listOf("A", "B"), providers.map { it.key })
        assertEquals(2, providers.first().calls)

        val models = TokenStats.groupByModel(rows)
        assertEquals("m2", models.first().key)
    }

    @Test
    fun formatsTokensAndRates() {
        assertEquals("690.1M", TokenStats.formatTokens(690_100_000))
        assertEquals("12.3k", TokenStats.formatTokens(12_300))
        assertEquals("456", TokenStats.formatTokens(456))
        assertEquals("—", TokenStats.formatRate(null))
        assertEquals("98.3%", TokenStats.formatRate(0.983f))
    }

    @Test
    fun dayStartSnapsToLocalMidnight() {
        // 2026-01-01 12:34:56.789 UTC
        val afternoon = 1_767_225_600_000L + 12 * HOUR + 34 * 60_000 + 56_000 + 789

        assertEquals(1_767_225_600_000L, TokenStats.dayStart(afternoon, utc))
    }

    @Test
    fun emptySummaryHasZeroTokensAndNullRates() {
        val summary = TokenStats.summarize(emptyList())

        assertEquals(0L, summary.totalTokens)
        assertEquals(0, summary.requests)
        assertEquals(0, summary.retries)
        assertNull(summary.successRate)
        assertNull(summary.cacheHitRate)
    }

    @Test
    fun summarySplitsOkAndFailedAndCachesOnlyWithPromptTokens() {
        val rows = listOf(
            row(0, ok = true),
            row(0, ok = false),
            row(0, ok = false)
        )
        val summary = TokenStats.summarize(rows)

        assertEquals(3, summary.requests)
        assertEquals(1, summary.okCount)
        assertEquals(2, summary.failedCount)
        assertEquals(1f / 3f, summary.successRate!!, 1E-6f)

        val noPrompt = TokenStats.summarize(listOf(row(0, prompt = 0, cached = 10, completion = 5)))
        assertNull(noPrompt.cacheHitRate)
        assertEquals(5L, noPrompt.totalTokens)
    }

    @Test
    fun seriesTodayCoversExactlyOneDay() {
        val now = 1_795_000_200_000L
        val todayStart = TokenStats.dayStart(now, utc)
        val rows = listOf(
            row(todayStart - 1, prompt = 1),                       // 昨天最后一毫秒
            row(todayStart + 23 * HOUR + 59 * 60_000, prompt = 2), // 今天最后一分钟
            row(todayStart + 24 * HOUR, prompt = 4)                // 明天 00:00
        )

        val points = TokenStats.series(rows, StatsRange.TODAY, now, utc)

        assertEquals(24, points.size)
        assertEquals(0L, points.first().promptTokens)
        assertEquals(2L, points.last().promptTokens)
        assertEquals(2L, points.sumOf { it.promptTokens })
    }

    @Test
    fun seriesWindowBoundsMatchRangeStart() {
        val now = 1_795_000_200_000L
        val todayStart = TokenStats.dayStart(now, utc)

        val month = TokenStats.series(
            listOf(
                row(todayStart - 29 * DAY, prompt = 1), // 窗口内第一天
                row(todayStart - 30 * DAY, prompt = 8)  // 窗口外
            ),
            StatsRange.MONTH,
            now,
            utc
        )
        assertEquals(30, month.size)
        assertEquals(1L, month.first().promptTokens)
        assertEquals(1L, month.sumOf { it.promptTokens })

        val all = TokenStats.series(
            listOf(
                row(todayStart - 29 * DAY, prompt = 1),
                row(todayStart - 30 * DAY, prompt = 8)
            ),
            StatsRange.ALL,
            now,
            utc
        )
        // ALL 从最早一条记录所在日画到今天：两天前的数据都要进桶，不能只画 30 天
        assertEquals(31, all.size)
        assertEquals(9L, all.sumOf { it.promptTokens })
    }

    @Test
    fun seriesAllStartsFromEarliestRecord() {
        val now = 1_795_000_200_000L
        val todayStart = TokenStats.dayStart(now, utc)

        // 60 天前有一条记录：轴要覆盖到那天，而不是固定 30 天
        val all = TokenStats.series(
            listOf(
                row(todayStart - 60 * DAY, prompt = 3),
                row(todayStart, prompt = 2)
            ),
            StatsRange.ALL,
            now,
            utc
        )

        assertEquals(61, all.size)
        assertEquals(5L, all.sumOf { it.promptTokens })
        assertEquals(3L, all.first().promptTokens)
        assertEquals(2L, all.last().promptTokens)
    }

    @Test
    fun seriesAllEmptyFallsBackTo30Days() {
        val now = 1_795_000_200_000L

        val all = TokenStats.series(emptyList(), StatsRange.ALL, now, utc)

        assertEquals(30, all.size)
        assertEquals(0L, all.sumOf { it.promptTokens })
    }

    @Test
    fun seriesAllCapsAtMaxBuckets() {
        val now = 1_795_000_200_000L
        val todayStart = TokenStats.dayStart(now, utc)

        // 远超上限的旧记录：桶数收敛到 MAX_BUCKETS，且最近的数据仍在窗口内
        val all = TokenStats.series(
            listOf(
                row(todayStart - 999 * DAY, prompt = 1),
                row(todayStart, prompt = 4)
            ),
            StatsRange.ALL,
            now,
            utc
        )

        assertEquals(TokenStats.MAX_BUCKETS, all.size)
        assertEquals(4L, all.last().promptTokens)
        // 999 天前的记录落在窗口外，不计入
        assertEquals(4L, all.sumOf { it.promptTokens })
    }

    @Test
    fun seriesWeekStartIsSixDaysBack() {
        val now = 1_795_000_200_000L
        val todayStart = TokenStats.dayStart(now, utc)

        val week = TokenStats.series(
            listOf(row(todayStart - 6 * DAY, prompt = 5)),
            StatsRange.WEEK,
            now,
            utc
        )

        assertEquals(7, week.size)
        assertEquals(5L, week.first().promptTokens)
    }

    @Test
    fun seriesBucketsAccumulateAllTokenKinds() {
        val now = 1_795_000_200_000L
        val start = TokenStats.rangeStart(StatsRange.TODAY, now, utc)

        val points = TokenStats.series(
            listOf(
                row(start + 100, prompt = 10, completion = 2, cached = 3),
                row(start + 200, prompt = 20, completion = 4, cached = 1),
                row(start + HOUR, prompt = 1)
            ),
            StatsRange.TODAY,
            now,
            utc
        )

        assertEquals(30L, points[0].promptTokens)
        assertEquals(6L, points[0].completionTokens)
        assertEquals(4L, points[0].cachedTokens)
        assertEquals(1L, points[1].promptTokens)
    }

    @Test
    fun groupFallbackKeysForBlankValues() {
        val rows = listOf(row(0, provider = "", model = ""))

        assertEquals("deepseek", TokenStats.groupByProvider(rows).first().key)
        assertEquals("(未知模型)", TokenStats.groupByModel(rows).first().key)
        assertEquals("Unknown model", TokenStats.groupByModel(rows, unknownModelLabel = "Unknown model").first().key)
    }

    @Test
    fun groupStatAggregatesRetriesAndRates() {
        val rows = listOf(
            row(0, provider = "A", model = "m", prompt = 10, completion = 0, retries = 2, ok = true),
            row(0, provider = "A", model = "m", prompt = 30, completion = 0, retries = 1, ok = false)
        )

        val group = TokenStats.groupByModel(rows).single()

        assertEquals(2, group.calls)
        assertEquals(40L, group.promptTokens)
        assertEquals(3, group.retries)
        assertEquals(1, group.okCount)
        assertEquals(0.5f, group.successRate!!, 1E-6f)
        assertEquals(40L, group.totalTokens)
    }

    @Test
    fun formatsTokenBoundaries() {
        assertEquals("0", TokenStats.formatTokens(0))
        assertEquals("999", TokenStats.formatTokens(999))
        assertEquals("1.0k", TokenStats.formatTokens(1_000))
        assertEquals("1.0M", TokenStats.formatTokens(1_000_000))
        assertEquals("1.2M", TokenStats.formatTokens(1_234_567))
        assertEquals("0.0%", TokenStats.formatRate(0f))
        assertEquals("100.0%", TokenStats.formatRate(1f))
    }

    @Test
    fun groupsAreSortedByTotalTokensDescending() {
        val rows = listOf(
            row(0, provider = "A", model = "small", prompt = 1, completion = 1),
            row(0, provider = "B", model = "big", prompt = 100, completion = 0)
        )

        assertTrue(TokenStats.groupByModel(rows).first().key == "big")
        assertTrue(TokenStats.groupByProvider(rows).first().key == "B")
    }

    @Test
    fun pageCountRoundsUpAndNeverReturnsZero() {
        assertEquals(1, TokenStats.pageCount(0, 20))
        assertEquals(1, TokenStats.pageCount(1, 20))
        assertEquals(1, TokenStats.pageCount(20, 20))
        assertEquals(2, TokenStats.pageCount(21, 20))
        assertEquals(53, TokenStats.pageCount(1060, 20))
    }

    @Test
    fun clampPageKeepsInRangeAndRecoversFromOverflow() {
        val size = 20
        // 删记录后总条数变少：原本停在第 2 页（共 21 条），删完只剩 20 条 → 必须回到第 1 页
        assertEquals(0, TokenStats.clampPage(1, 20, size))
        // 全删光也要收敛到唯一的空页，不能出现负数页号
        assertEquals(0, TokenStats.clampPage(4, 0, size))
        // 1060 条 = 53 页，页号 0..52
        assertEquals(52, TokenStats.clampPage(52, 1060, size))
        assertEquals(2, TokenStats.clampPage(99, 53, size))
        assertEquals(52, TokenStats.clampPage(99, 1060, size))
    }

    @Test
    fun summarizeAndArchiveSplitColdWarmAndCacheCreation() {
        val rows = listOf(
            TokenStatEntity(
                createdAt = 1000L,
                providerId = "anthropic",
                providerName = "Anthropic",
                model = "claude",
                promptTokens = 10_000,
                completionTokens = 500,
                cachedTokens = 0,
                cacheCreationTokens = 9_500,
                isWarmRound = false
            ),
            TokenStatEntity(
                createdAt = 2000L,
                providerId = "anthropic",
                providerName = "Anthropic",
                model = "claude",
                promptTokens = 12_000,
                completionTokens = 600,
                cachedTokens = 9_600,
                cacheCreationTokens = 0,
                isWarmRound = true
            )
        )
        val summary = TokenStats.summarize(rows)
        assertEquals(9_500L, summary.cacheCreationTokens)
        assertEquals(10_000L, summary.coldPromptTokens)
        assertEquals(0L, summary.coldCachedTokens)
        assertEquals(12_000L, summary.warmPromptTokens)
        assertEquals(9_600L, summary.warmCachedTokens)
        assertEquals(0.0f, summary.coldCacheHitRate!!, 0.0001f)
        assertEquals(0.8f, summary.warmCacheHitRate!!, 0.0001f)

        val archived = TokenStats.summarizeArchived(TokenStats.accumulateArchive(rows))
        assertEquals(9_500L, archived.cacheCreationTokens)
        assertEquals(12_000L, archived.warmPromptTokens)
        assertEquals(9_600L, archived.warmCachedTokens)
        val merged = TokenStats.mergeSummary(summary, archived)
        assertEquals(19_000L, merged.cacheCreationTokens)
        assertEquals(0.8f, merged.warmCacheHitRate!!, 0.0001f)
    }

    private companion object {
        const val HOUR = 60L * 60 * 1000
        const val DAY = 24L * HOUR
    }
}
