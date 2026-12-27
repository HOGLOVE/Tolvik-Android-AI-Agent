package com.mobileagent.ui.settings

import com.mobileagent.data.stats.StatsRange
import com.mobileagent.data.stats.TokenStats
import com.mobileagent.model.TokenStatEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TokenStatsUiTest {

    private fun row(prompt: Int, completion: Int, id: Long = 0L) = TokenStatEntity(
        id = id,
        createdAt = 1_700_000_000_000,
        providerId = "openai",
        providerName = "OpenAI",
        model = "gpt-4o",
        promptTokens = prompt,
        completionTokens = completion
    )

    /**
     * 保存单价后用 copy 更新 stats 镜像，费用必须立刻重算
     * （修复前只有 loadStats 会更新单价，费用卡片一直显示旧值）。
     */
    @Test
    fun priceUpdateRecomputesEstimatedCost() {
        val base = TokenStatsUi(
            range = StatsRange.WEEK,
            now = 0L,
            rows = listOf(row(1_000_000, 500_000))
        )
        assertNull(base.estimatedCost)

        val withPrices = base.copy(inputPricePerM = 2.0, outputPricePerM = 4.0)
        assertEquals(2.0 + 2.0, withPrices.estimatedCost ?: -1.0, 1e-9)

        // copy 出来的新实例自己算，原实例的缓存不受影响
        assertNull(base.estimatedCost)
    }

    /**
     * 单条删除后：records 变少可能让当前页越界，必须把页号收敛回合法区间，
     * 且 rows（聚合源）要重新赋值，否则图表/汇总还是删前的数字。
     * 这里用 TokenStatsUi.copy 复现 ViewModel.deleteStat 的状态流转。
     */
    @Test
    fun deleteRecordRecomputesRowsAndClampsPage() {
        val base = TokenStatsUi(
            range = StatsRange.WEEK,
            now = 0L,
            rows = listOf(row(1, 2, id = 10), row(3, 4, id = 42), row(5, 6, id = 43)),
            records = listOf(row(7, 8, id = 42)),
            totalRecords = 21,
            pageIndex = 1
        )
        val deletedId = 42L

        // 删除第 42 号行后重新取到的 rows（少了 1 条）与回填页
        val nextRows = base.rows.filterNot { it.id == deletedId }
        val nextTotal = base.totalRecords - 1
        val next = base.copy(
            rows = nextRows,
            records = base.records.filterNot { it.id == deletedId },
            totalRecords = nextTotal,
            pageIndex = TokenStats.clampPage(base.pageIndex, nextTotal, 20)
        )

        assertEquals(2, next.summary.requests)
        assertEquals(2, next.rows.size)
        assertEquals(listOf(10L, 43L), next.rows.map { it.id })
        // 21 → 20 条后只剩 1 页，停在越界的第 2 页会被拉回第 1 页
        assertEquals(0, next.pageIndex)
        assertTrue(next.records.isEmpty())
    }

    /**
     * 按范围删除后 rows 被删空：汇总/趋势/分组必须跟着变空（空态由 summary 推导），
     * 页号归 0，records 与 totalRecords 也要是删后的值，不能留删前的数字。
     */
    @Test
    fun afterRangeDeletionWithNoRowsLeftShowsEmptyState() {
        val base = TokenStatsUi(
            range = StatsRange.TODAY,
            now = 1_795_000_200_000,
            rows = listOf(row(10, 20, id = 1), row(30, 40, id = 2)),
            records = listOf(row(10, 20, id = 1)),
            totalRecords = 5,
            pageIndex = 0,
            inputPricePerM = 3.0,
            outputPricePerM = 15.0
        )

        val next = base.afterRangeDeletion(
            rows = emptyList(),
            archive = emptyList(),
            totalRecords = 0,
            records = emptyList()
        )

        assertEquals(0, next.summary.requests)
        assertTrue(next.rows.isEmpty())
        assertTrue(next.records.isEmpty())
        assertEquals(0, next.totalRecords)
        assertEquals(0, next.pageIndex)
        // 删空后 token 归零，按已确立的契约费用是 $0.00（不是 null）：
        // null 只表示「两个单价都没配」，见 TokenStatsCostTest.zeroTokensCostZeroWhenPricesConfigured。
        // 单价本身仍留在状态里，配好价格就能立刻重算。
        assertEquals(0.0, next.estimatedCost ?: -1.0, 1e-9)
        // 范围与单价不能被删除动作带走
        assertEquals(StatsRange.TODAY, next.range)
        assertEquals(3.0, next.inputPricePerM, 1e-9)
        assertEquals(15.0, next.outputPricePerM, 1e-9)
    }

    /**
     * 按范围删除后仍有记录（例如今天删空、近 7 天还剩别的天）：
     * rows/records 换成删后的值，页号按新总数收敛，其他字段不动。
     */
    @Test
    fun afterRangeDeletionKeepsSurvivingRowsAndClampsPage() {
        val base = TokenStatsUi(
            range = StatsRange.WEEK,
            now = 0L,
            rows = listOf(row(1, 2, id = 10), row(3, 4, id = 42)),
            records = listOf(row(7, 8, id = 42)),
            totalRecords = 21,
            pageIndex = 1,
            inputPricePerM = 2.0,
            outputPricePerM = 4.0
        )

        val survivors = listOf(row(1, 2, id = 10))
        val next = base.afterRangeDeletion(
            rows = survivors,
            archive = emptyList(),
            totalRecords = 20,
            records = emptyList()
        )

        assertEquals(1, next.summary.requests)
        assertEquals(listOf(10L), next.rows.map { it.id })
        // 21 → 20 条后只剩 1 页，越界的第 2 页被拉回第 1 页
        assertEquals(0, next.pageIndex)
        assertEquals(20, next.totalRecords)
        assertTrue(next.records.isEmpty())
        assertEquals(StatsRange.WEEK, next.range)
        // 费用按「每 1M token 单价」折算：1 prompt + 2 completion，单价 2 / 4 → 1e-6 美元
        assertEquals(1.0e-5, next.estimatedCost ?: -1.0, 1e-12)
    }

    /**
     * 删除后总数变大（并发写入）时不收缩页号：clampPage 只在越界时才动，
     * 正常停在第 3 页的状态不能被打回第 1 页。
     */
    @Test
    fun afterRangeDeletionKeepsValidPageIndex() {
        val base = TokenStatsUi(range = StatsRange.MONTH, pageIndex = 2, totalRecords = 60)
        val next = base.afterRangeDeletion(
            rows = listOf(row(1, 1, id = 1)),
            archive = emptyList(),
            totalRecords = 60,
            records = listOf(row(1, 1, id = 1))
        )
        assertEquals(2, next.pageIndex)
    }

    /**
     * 范围删除确认弹窗里的条数必须等于当前范围内的记录数（summary.requests），
     * 而不是全表 totalRecords —— 否则「今天」只剩 1 条时弹窗会说删 N 条全表的数。
     * 全范围时两者才相等。
     */
    @Test
    fun rangeDeleteDialogCountsOnlyCurrentRange() {
        val rows = listOf(row(1, 1, id = 1), row(2, 2, id = 2), row(3, 3, id = 3))
        val scoped = TokenStatsUi(range = StatsRange.TODAY, rows = rows, totalRecords = 99)

        assertEquals(3, scoped.summary.requests)
        assertTrue(scoped.totalRecords > scoped.summary.requests)

        // 删空后弹窗应显示 0 条，且界面走 stats_empty 空态（summary.requests == 0）
        val emptied = scoped.afterRangeDeletion(
            rows = emptyList(),
            archive = emptyList(),
            totalRecords = 96,
            records = emptyList()
        )
        assertEquals(0, emptied.summary.requests)

        // 全范围：范围内条数 == 全表条数
        val all = TokenStatsUi(range = StatsRange.ALL, rows = rows, totalRecords = rows.size)
        assertEquals(all.totalRecords, all.summary.requests)
    }
}
