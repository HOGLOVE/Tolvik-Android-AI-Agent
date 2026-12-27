package com.mobileagent.agent

import com.mobileagent.model.ThinkingLevel
import com.mobileagent.net.ModelCapabilities
import com.mobileagent.net.WireMessage
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.23.118 超限修复三件套的单测。
 *
 * 现场：窗口 128000、思考档 high（输出预留 32768 被 25% 钳到 32000）、安全余量 6400，
 * 可用输入 89600，实测估算 89726 —— 超 126 tokens（0.14%）就整轮失败，且：
 * ① 只降一档历史（且至少留最近 6 条），无第二档；
 * ② 文案建议的 high→low 自动降档根本没实现；
 * ③ 降级结果不回写，下一轮重读完整历史必然再失败。
 */
class BudgetDegradeV118Test {

    // ---------- ① 自动降档：逐档下调 ----------

    private fun caps(supported: List<String> = emptyList()): ModelCapabilities = ModelCapabilities(
        id = "m",
        contextWindowTokens = 128_000,
        maxOutputTokens = 32_000,
        supportedEfforts = supported
    )

    @Test
    fun `自动降档逐级下调 每一步都严格更弱`() {
        val c = caps()
        assertEquals("max→high", "high", nextLowerReasoningEffort("max", "m", c))
        assertEquals("high→medium", "medium", nextLowerReasoningEffort("high", "m", c))
        assertEquals("medium→low", "low", nextLowerReasoningEffort("medium", "m", c))
        // 最低档不再降：再降等于关闭思考。
        assertNull("low 已是最低档", nextLowerReasoningEffort("low", "m", c))
        assertNull("none 不再降", nextLowerReasoningEffort("none", "m", c))
    }

    @Test
    fun `自动降档只在模型声明的档位里挑`() {
        val c = caps(listOf("high", "low"))
        // medium 未声明：不能选它，必须跳到 low。
        assertEquals("low", nextLowerReasoningEffort("high", "m", c))
        // low 已是声明里最低，不能再降。
        assertNull(nextLowerReasoningEffort("low", "m", c))
    }

    @Test
    fun `无思考档位时不降档`() {
        assertNull(nextLowerReasoningEffort(null, "m", caps()))
        assertNull(nextLowerReasoningEffort("", "m", caps()))
        // 未知档位（既不在通用表也不在声明里）也不降，避免乱猜。
        assertNull(nextLowerReasoningEffort("turbo", "m", caps()))
    }

    @Test
    fun `逐档循环降级能在中档通过时停下 不一路降到底`() {
        // 模拟「超限 → 每降一档重算 → 首次不超就停」的循环（AgentRunner 里的 while）。
        val c = caps()
        val perEffortReserve = mapOf("high" to 32_000, "medium" to 16_384, "low" to 8_192)
        val window = 128_000
        val margin = window * 5 / 100
        val estimate = 95_000
        var effort: String? = "high"
        var steps = 0
        while (true) {
            val reserve = perEffortReserve[effort] ?: 32_000
            val allowed = window - reserve - margin
            if (estimate <= allowed) break
            val next = nextLowerReasoningEffort(effort, "m", c) ?: break
            effort = next
            steps++
        }
        // high: 89600（不够）→ medium: 105216（够）→ 停。不应继续降到 low。
        assertEquals("应在 medium 停下", "medium", effort)
        assertEquals("只降一档就够", 1, steps)
    }

    // ---------- ② 历史降级第二档 ----------

    /** 内容互不相同的历史条目（严格哈希要能区分同角色同长度的消息）。 */
    private fun numbered(count: Int, role: String, chars: Int): List<HistoryItem> =
        List(count) { i ->
            HistoryItem(
                wire = WireMessage(role = role, content = JsonPrimitive("#$i-" + "x".repeat(chars)))
            )
        }

    private fun toolItem(id: String, chars: Int): HistoryItem = HistoryItem(
        wire = WireMessage(
            role = "tool",
            content = JsonPrimitive("y".repeat(chars)),
            toolCallId = id,
            name = "run_shell"
        )
    )

    @Test
    fun `第二档降级保留最近两条 比第一档丢得更多`() {
        val history = numbered(6, "user", 2_000) + numbered(6, "assistant", 2_000)
        // needChars 大到第一档撞上「至少留 6 条」的上限，第二档才有空间继续丢。
        val first = degradeHistoryForBudget(history, needChars = 20_000, minRecent = 6)
        val second = degradeHistoryForBudget(history, needChars = 20_000, minRecent = 2)
        assertEquals("第一档保留 6 条", 6, first.size)
        assertEquals("第二档只保留 2 条", 2, second.size)
        assertTrue("第二档必须丢得更多", second.size < first.size)
        assertEquals("尾部仍是同一条", history.last(), second.last())
    }

    @Test
    fun `第二档也遵守首条不能是 tool 的不变式`() {
        // 切点正好落在 tool 消息上（且已到 minRecent 上限）：必须继续往后推。
        val history = listOf(
            numbered(1, "user", 1_000)[0],
            numbered(1, "assistant", 1_000)[0],
            numbered(1, "user", 1_000)[0],
            numbered(1, "assistant", 1_000)[0],
            toolItem("call_1", 1_000),
            numbered(1, "assistant", 1_000)[0],
            numbered(1, "user", 1_000)[0]
        )
        val second = degradeHistoryForBudget(history, needChars = 4_000, minRecent = 2)
        assertTrue("降级后不能以 tool 开头", second.first().wire.role != "tool")
        assertEquals("尾部仍是同一条", history.last(), second.last())
    }

    @Test
    fun `条数不超过下限时第二档也不降级`() {
        val two = numbered(2, "user", 1_000)
        assertTrue("只有两条时不能再丢", degradeHistoryForBudget(two, 5_000, minRecent = 2).isEmpty())
    }

    // ---------- ③ 水位：持久化降级结果 ----------

    @Test
    fun `水位能描述丢弃位置 并在下一轮重建历史里重新定位`() {
        val history = numbered(5, "user", 1_000) + numbered(5, "assistant", 1_000)
        val degraded = degradeHistoryForBudget(history, needChars = 3_000, minRecent = 6)
        assertEquals("应丢 3 条", 7, degraded.size)

        val watermark = degradeHistoryWatermark(history, degraded)
        assertNotNull("降级应产出水位", watermark)
        val parsed = parseHistoryDegradeWatermark(watermark)
        assertNotNull(parsed)
        assertEquals("丢弃条数应等于被丢的 3 条", 3, parsed!!.droppedCount)

        // 下一轮从 DB 重建出的同样是这份完整历史：应用水位后应与当轮降级结果一致。
        val nextRound = applyHistoryDegradeWatermark(history, watermark)
        assertEquals("下一轮应复用同一降级结果", degraded, nextRound)
    }

    @Test
    fun `水位嵌入摘要后可取出 且剥离后不残留`() {
        val history = numbered(5, "user", 1_000) + numbered(5, "assistant", 1_000)
        val degraded = degradeHistoryForBudget(history, needChars = 3_000, minRecent = 6)
        val watermark = degradeHistoryWatermark(history, degraded)!!

        val embedded = embedHistoryDegradeWatermark("旧的会话摘要", watermark)
        assertNotNull(embedded)
        assertTrue("原摘要内容要保留", embedded!!.contains("旧的会话摘要"))
        assertEquals("水位能原样取回", watermark, extractHistoryDegradeWatermark(embedded))
        val stripped = stripHistoryDegradeWatermark(embedded)
        assertFalse("剥离后不得残留注释块", stripped.contains("TOLVIK_HISTORY_WATERMARK"))
        assertEquals("剥离后应还原摘要正文", "旧的会话摘要", stripped.trim())
    }

    @Test
    fun `只有水位没有摘要时也能嵌入`() {
        val history = numbered(5, "user", 1_000) + numbered(5, "assistant", 1_000)
        val degraded = degradeHistoryForBudget(history, needChars = 3_000, minRecent = 6)
        val watermark = degradeHistoryWatermark(history, degraded)!!
        val embedded = embedHistoryDegradeWatermark(null, watermark)
        assertNotNull(embedded)
        assertEquals(watermark, extractHistoryDegradeWatermark(embedded))
        assertEquals("剥离后应回到空串", "", stripHistoryDegradeWatermark(embedded).trim())
    }

    @Test
    fun `水位锚点失效时原样返回历史 不误删`() {
        val history = numbered(5, "user", 1_000) + numbered(5, "assistant", 1_000)
        val degraded = degradeHistoryForBudget(history, needChars = 3_000, minRecent = 6)
        val watermark = degradeHistoryWatermark(history, degraded)!!

        // 换一份内容完全不同的历史：锚点找不到，必须原样返回，不能瞎裁。
        val other = numbered(10, "user", 777)
        val outcome = resolveHistoryDegradeWatermark(other, watermark)
        assertFalse("锚点失配", outcome.matched)
        assertEquals("失配时不得改动历史", other, outcome.items)
        assertEquals(0, outcome.dropped)
    }

    @Test
    fun `没有丢弃时不产出水位`() {
        val history = numbered(4, "user", 1_000)
        assertNull("条数不足未降级", degradeHistoryWatermark(history, history))
        assertNull("未丢任何条目", degradeHistoryWatermark(history, emptyList()))
        assertNull("空历史", degradeHistoryWatermark(emptyList(), emptyList()))
    }

    @Test
    fun `水位格式不合法时解析返回空 不崩`() {
        assertNull(parseHistoryDegradeWatermark(null))
        assertNull(parseHistoryDegradeWatermark(""))
        assertNull(parseHistoryDegradeWatermark("garbage"))
        assertNull(parseHistoryDegradeWatermark("tolvik-history-watermark-v1|0|abc|-"))
        assertNull(parseHistoryDegradeWatermark("tolvik-history-watermark-v1|3||-"))
        assertNull(parseHistoryDegradeWatermark("tolvik-history-watermark-v1|notanumber|abc|-"))
    }

    @Test
    fun `tool 结果跨轮渲染变化时用宽松锚点仍能定位`() {
        // 锚点正好是那条 tool 消息（带 toolCallId，强身份）。
        val history = numbered(3, "user", 1_000) +
            listOf(toolItem("call_abc123", 500)) +
            numbered(6, "assistant", 1_000)
        val degraded = degradeHistoryForBudget(history, needChars = 3_000, minRecent = 6)
        assertEquals("丢到 tool 之后", 6, degraded.size)

        val watermark = degradeHistoryWatermark(history, degraded)
        assertNotNull("带 tool 锚点的水位应可生成", watermark)
        val parsed = parseHistoryDegradeWatermark(watermark)!!
        assertNotNull("tool 消息应有宽松锚点（toolCallId）", parsed.looseHash)

        // 下一轮该 tool 结果渲染得更长（截断位置不同）→ 严格哈希失配，宽松哈希仍命中。
        val nextRound = history.mapIndexed { index, h ->
            if (index == 3) HistoryItem(
                wire = h.wire.copy(content = JsonPrimitive("y".repeat(900)))
            ) else h
        }
        val outcome = resolveHistoryDegradeWatermark(nextRound, watermark)
        assertTrue("宽松锚点应命中", outcome.matched)
        assertEquals("应丢到同一条之后", degraded.size, outcome.items.size)
    }

    @Test
    fun `水位应用仍保留最近若干条的下限`() {
        val history = numbered(5, "user", 1_000) + numbered(5, "assistant", 1_000)
        val degraded = degradeHistoryForBudget(history, needChars = 3_000, minRecent = 6)
        val watermark = degradeHistoryWatermark(history, degraded)!!
        // minRecent 比总条数还大：不得把历史裁空，也不得误报「丢过」。
        val outcome = resolveHistoryDegradeWatermark(history, watermark, minRecent = 50)
        assertEquals("一条都不该丢", history, outcome.items)
        assertEquals(0, outcome.dropped)
    }

    // ---------- ④ 降档结果回写会话覆盖 ----------

    @Test
    fun `wire 档位能映射回会话可持久化的思考档位`() {
        assertEquals(ThinkingLevel.OFF, thinkingLevelForWireEffort("none"))
        assertEquals(ThinkingLevel.LOW, thinkingLevelForWireEffort("low"))
        assertEquals(ThinkingLevel.LOW, thinkingLevelForWireEffort("minimal"))
        assertEquals(ThinkingLevel.MEDIUM, thinkingLevelForWireEffort("medium"))
        assertEquals(ThinkingLevel.HIGH, thinkingLevelForWireEffort("high"))
        assertEquals(ThinkingLevel.MAX, thinkingLevelForWireEffort("max"))
        assertEquals(ThinkingLevel.MAX, thinkingLevelForWireEffort("maximum"))
        assertEquals(ThinkingLevel.HIGH, thinkingLevelForWireEffort(" HIGH "))
        // 映射不出来的值宁可不写，也不写一个还原时会被当未知值丢掉的串。
        assertNull(thinkingLevelForWireEffort(null))
        assertNull(thinkingLevelForWireEffort(""))
        assertNull(thinkingLevelForWireEffort("turbo"))
    }
}
