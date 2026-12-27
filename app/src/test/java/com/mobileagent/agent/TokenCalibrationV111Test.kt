package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * 1.23.111 token 系数校准（3.0 → 2.5 字符/token）的真机 usage 样本回归。
 *
 * 三组样本来自线上日志的 `estimated vs prompt_tokens`：
 * 55_376/62_113、46_608/51_789、46_720/51_883。旧口径（3 字符/token × 1.08 结构余量，
 * 有效系数 2.778）系统性低估约 10%，导致预检把已超窗口的请求判为「还有余量」而放行。
 *
 * 字符数不是直接观测值：由旧口径估算值反推区间（`ceil(chars × 108 ÷ 300) == E`），
 * 区间内每个整数都参与断言，避免写死某个候选字符数。
 */
class TokenCalibrationV111Test {

    private data class UsageSample(val legacyEstimate: Int, val actualPromptTokens: Int)

    private val samples = listOf(
        UsageSample(55_376, 62_113),
        UsageSample(46_608, 51_789),
        UsageSample(46_720, 51_883)
    )

    /** 旧口径（1.23.110 及以前）：`ceil(chars × 108 ÷ 300)`。 */
    private fun legacyEstimate(chars: Long): Long = (chars * 108L + 299L) / 300L

    /** 反推满足 `legacyEstimate(chars) == estimate` 的全部字符数。 */
    private fun charsRangeForLegacy(estimate: Int): LongRange {
        val lo = (estimate.toLong() * 300L - 299L + 107L) / 108L
        val hi = estimate.toLong() * 300L / 108L
        return lo..hi
    }

    @Test
    fun `三组真机 usage 样本在 2点5口径下偏差收敛到 1点5个百分点内`() {
        samples.forEach { sample ->
            val range = charsRangeForLegacy(sample.legacyEstimate)
            assertTrue("样本 ${sample.legacyEstimate} 反推出的字符区间为空", range.first <= range.last)
            range.forEach { chars ->
                assertEquals(
                    "旧口径应能从 $chars 字符复现估算值 ${sample.legacyEstimate}",
                    sample.legacyEstimate.toLong(),
                    legacyEstimate(chars)
                )
                val calibrated = RequestBudget.estimateInputTokensFromChars(chars, 0)
                val deviation = abs(calibrated - sample.actualPromptTokens).toDouble() /
                    sample.actualPromptTokens
                assertTrue(
                    "$chars 字符 → $calibrated tokens，相对 usage ${sample.actualPromptTokens} " +
                        "偏差 $deviation（应 ≤ 0.015）",
                    deviation <= 0.015
                )
                // 2.5 取的是实测区间上沿：校准后不得再系统性低估（宁可多估 0.8% 也不撞墙）。
                assertTrue(
                    "$chars 字符 → $calibrated tokens 仍低于 usage ${sample.actualPromptTokens} 的 98.5%",
                    calibrated >= sample.actualPromptTokens * 0.985
                )
            }
        }
    }

    @Test
    fun `旧口径在同一批样本上系统性低估约 10 个百分点`() {
        samples.forEach { sample ->
            val low = (sample.actualPromptTokens - sample.legacyEstimate).toDouble() /
                sample.actualPromptTokens
            assertTrue(
                "旧口径对 ${sample.actualPromptTokens} 的低估比例 $low 应 ≥ 0.09",
                low >= 0.09
            )
        }
    }

    @Test
    fun `校准系数常量与派生估算器同口径`() {
        assertEquals(2.5, RequestBudget.CHARS_PER_TOKEN, 0.0)
        samples.forEach { sample ->
            val chars = charsRangeForLegacy(sample.legacyEstimate).first
            assertEquals(
                "TokenBudget 的字符数估算与 RequestBudget 预检口径必须一致",
                RequestBudget.estimateInputTokensFromChars(chars, 0),
                TokenBudget.estimateTokensFromCharCount(chars.toInt())
            )
        }
    }
}
