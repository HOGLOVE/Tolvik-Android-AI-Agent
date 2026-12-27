package com.mobileagent.agent

import com.mobileagent.model.ROLE_TOOL
import com.mobileagent.net.ChatRequest
import com.mobileagent.net.ModelCatalog
import com.mobileagent.net.WireMessage
import com.mobileagent.net.maxOutputOverrideOf
import com.mobileagent.net.upsertMaxOutputOverride
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.23.36 输入预算撞墙修复的契约用例。
 *
 * 线上故障（11-17 15:34）：128K 窗口 + high 思考 + 54 个工具，历史被压到水位线后
 * 序列化 162,797 字符，预检估算 58,607 tokens 超出额度 57,600，整轮对话被
 * IllegalArgumentException 判死，且下一句仍然超。
 *
 * 三处根因各有一组用例：
 * - 口径分裂（R1）→ [预算层水位加固定开销后仍在预检额度内]
 * - 硬失败无降级（R2）→ [超限降级只丢最老历史并保留最近若干条]
 * - 档位预留不分级（R3）→ [预留档位分级且受窗口比例约束]
 */
class BudgetCaliberV36Test {

    // ---------- R1：预算层与预检层必须互为逆运算 ----------

    /**
     * 用历史水位 + 固定开销铺满请求，断言预检仍然放行。
     *
     * 这是本次故障的**直接回归**：修复前预算层按 `tokens×3` 给的额度比预检宽 8%，
     * 只要历史用满水位，序列化后的 JSON 结构开销就会把请求顶过上限。
     */
    @Test
    fun `预算层水位加固定开销后仍在预检额度内`() {
        // 只列「配置自洽」的组合：预留不超过窗口的 25%，与 effectiveOutputReserve 的钳制一致。
        data class Case(val window: Int, val reserve: Int, val label: String)

        listOf(
            Case(128_000, 32_000, "128K + high（线上现场）"),
            Case(200_000, 32_768, "200K + high"),
            Case(1_048_576, 32_768, "1M + high"),
            Case(256_000, 64_000, "256K + 旧半窗预留")
        ).forEach { case ->
            val historyChars = historyBudgetChars(case.window, case.reserve)
            // 线上实测固定开销：系统提示 9,185 字符、54 个工具的 schema 16,833 字符。
            val systemChars = 9_185
            val schemaChars = 16_833
            val messages = buildList {
                var remain = historyChars
                var index = 0
                while (remain > 0) {
                    val n = minOf(remain, 4_000)
                    add(
                        WireMessage(
                            role = if (index % 2 == 0) "user" else "assistant",
                            content = JsonPrimitive("字".repeat(n))
                        )
                    )
                    remain -= n
                    index++
                }
                add(WireMessage(role = "system", content = JsonPrimitive("s".repeat(systemChars))))
                // schema 在真实请求里走 tools 字段，这里用等长正文占位，保证字符量一致。
                add(WireMessage(role = "system", content = JsonPrimitive("t".repeat(schemaChars))))
            }
            val request = ChatRequest(model = "probe", messages = messages)
            val estimate = RequestBudget.estimate(
                request,
                case.window,
                maxOutputTokens = null,
                fallbackOutputReserve = case.reserve
            )
            assertFalse(
                "${case.label}：铺满水位 ${historyChars + systemChars + schemaChars} 字符后仍超限 " +
                    "(${estimate.estimatedInputTokens}/${estimate.allowedInputTokens})",
                estimate.exceeds
            )
            // 余量必须真实存在，不能靠「刚好压线」通过。
            assertTrue(
                "${case.label}：余量过窄 ${estimate.allowedInputTokens - estimate.estimatedInputTokens} tokens",
                estimate.allowedInputTokens - estimate.estimatedInputTokens > 200
            )
        }
    }

    @Test
    fun `字符与令牌换算互为逆运算`() {
        listOf(1_000, 8_192, 32_768, 57_600, 89_600, 930_612).forEach { tokens ->
            val chars = RequestBudget.contentCharsForInputTokens(tokens)
            val back = RequestBudget.estimateInputTokensFromChars(chars.toLong(), 0)
            assertTrue("$tokens tokens → $chars 字符 → $back tokens 不应超出原额度", back <= tokens)
            // 也不应过度保守：字符再多 1 个就会超。
            val over = RequestBudget.estimateInputTokensFromChars(chars.toLong() + 1, 0)
            assertTrue("$chars 字符的换算精度过差（+1 字符仍不超）", over > tokens || chars == 0)
        }
    }

    // ---------- R3：预留档位与窗口比例 ----------

    @Test
    fun `预留档位分级且受窗口比例约束`() {
        // 档位分级：low 与 none 同档，medium 居中，high 32K，max 仍可到 128K。
        assertEquals(8_192, RequestBudget.outputReserveFor("none"))
        assertEquals(8_192, RequestBudget.outputReserveFor("low"))
        assertEquals(16_384, RequestBudget.outputReserveFor("medium"))
        assertEquals(32_768, RequestBudget.outputReserveFor("high"))
        assertEquals(131_072, RequestBudget.outputReserveFor("max"))
        assertEquals(32_768, RequestBudget.outputReserveFor(null))

        // 窗口比例：128K 窗口下 high 被钳到 32,000（25%），而不是旧的 64,000（50%）。
        assertEquals(32_000, RequestBudget.effectiveOutputReserve(128_000, null, 32_768))
        // max 档同样受比例约束：1M 窗口 25% = 262,144 > 131,072，仍取 131,072。
        assertEquals(131_072, RequestBudget.effectiveOutputReserve(1_048_576, null, 131_072))
        // 小窗口至少保留 1 token 输出空间，不为 0。
        assertEquals(1, RequestBudget.effectiveOutputReserve(1, null, 32_768))
    }

    @Test
    fun `128K 窗口下输入额度相比旧半窗口径显著提升`() {
        val plan = ContextBudgetManager.plan(
            com.mobileagent.model.AppSettings(
                model = "deepseek-v4.1-flash",
                contextWindowTokens = 128_000,
                thinkingLevel = com.mobileagent.model.ThinkingLevel.HIGH
            )
        )
        val candidate = plan.candidates.single()
        // 修复前：128000 − 64000 − 6400 = 57,600
        assertEquals(89_600, candidate.inputBudgetTokens)
        assertEquals(32_000, candidate.outputReserveTokens)
        assertEquals(6_400, candidate.safetyMarginTokens)
    }

    // ---------- R2：超限降级 ----------

    private fun item(role: String, chars: Int, name: String? = null): HistoryItem = HistoryItem(
        wire = WireMessage(
            role = role,
            content = JsonPrimitive("x".repeat(chars)),
            name = name
        )
    )

    @Test
    fun `超限降级只丢最老历史并保留最近若干条`() {
        val history = buildList {
            repeat(5) { add(item("user", 1_000)) }
            repeat(5) { add(item("assistant", 1_000)) }
        }
        val degraded = degradeHistoryForBudget(history, needChars = 3_000, minRecent = 6)
        assertEquals("应丢弃 3 条最老消息", 7, degraded.size)
        assertEquals(history.last(), degraded.last())
        assertEquals(history[3], degraded.first())
    }

    @Test
    fun `超限降级跳过被丢弃的孤儿工具结果`() {
        // 切点正好落在 tool 消息上：必须继续向后推，否则请求会以孤儿 tool 开头（接口 400）。
        val history = listOf(
            item("user", 1_000),
            item("assistant", 1_000),
            item(ROLE_TOOL, 1_000, name = "run_shell"),
            item(ROLE_TOOL, 1_000, name = "run_shell"),
            item("assistant", 1_000),
            item("user", 1_000),
            item("assistant", 1_000),
            item("user", 1_000)
        )
        val degraded = degradeHistoryForBudget(history, needChars = 1_500, minRecent = 3)
        assertTrue("降级后不能以 tool 开头", degraded.first().wire.role != ROLE_TOOL)
        assertEquals(history.last(), degraded.last())
    }

    @Test
    fun `条数不足或无需让位时不做降级`() {
        val small = List(4) { item("user", 1_000) }
        assertTrue(degradeHistoryForBudget(small, 2_000, minRecent = 6).isEmpty())
        assertTrue(degradeHistoryForBudget(small, 0, minRecent = 2).isEmpty())
    }

    // ---------- D：最大输出覆盖表 ----------

    @Test
    fun `最大输出覆盖可写入 读取 并可清除`() {
        val model = "DeepSeek-V4.1-Flash-1017"
        val written = upsertMaxOutputOverride("", model, 8_192)
        assertTrue(written.contains("maxOutputTokens"))
        assertEquals(8_192, maxOutputOverrideOf(written, model))
        // 大小写/后缀不同的同一模型也要读到（与解析器同口径）。
        assertEquals(8_192, maxOutputOverrideOf(written, "deepseek-v4.1-flash"))

        // 写第二个模型：不得覆盖第一个。
        val two = upsertMaxOutputOverride(written, "other-model", 16_384)
        assertEquals(8_192, maxOutputOverrideOf(two, model))
        assertEquals(16_384, maxOutputOverrideOf(two, "other-model"))

        // null = 清除该模型的字段；另一个模型保留。
        val cleared = upsertMaxOutputOverride(two, model, null)
        assertNull(maxOutputOverrideOf(cleared, model))
        assertEquals(16_384, maxOutputOverrideOf(cleared, "other-model"))

        // 清空最后一个模型 → 空串（不留下 "{}" 噪音）。
        assertEquals("", upsertMaxOutputOverride(cleared, "other-model", null))
    }

    @Test
    fun `坏 JSON 不致命_可重新建立覆盖表`() {
        assertEquals(4_096, maxOutputOverrideOf(upsertMaxOutputOverride("{not json", "m", 4_096), "m"))
        assertNull(maxOutputOverrideOf("{not json", "m"))
    }

    // ---------- D：模型 id 后缀兼容 ----------

    @Test
    fun `模型 id 版本后缀不影响目录命中`() {
        assertEquals("deepseek-v4.1-flash", ModelCatalog.normalize("DeepSeek-V4.1-Flash-1017"))
        assertEquals("deepseek-v4.1-flash", ModelCatalog.normalize("deepseek-v4.1-flash-20261117"))
        assertEquals("deepseek-v4.1-flash", ModelCatalog.normalize("deepseek-v4.1-flash-preview"))
        assertEquals("deepseek-v4.1-flash", ModelCatalog.normalize("vendor/deepseek-v4.1-flash"))
        // 合法 id 不能被误剥：o3-mini、glm-4.6 本身带连字符/小数。
        assertEquals("o3-mini", ModelCatalog.normalize("o3-mini"))
        assertEquals("glm-4.6", ModelCatalog.normalize("glm-4.6"))
        assertEquals("gpt-4.1", ModelCatalog.normalize("gpt-4.1"))
    }
}
