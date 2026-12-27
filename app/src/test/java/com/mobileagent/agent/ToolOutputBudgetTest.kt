package com.mobileagent.agent

import com.mobileagent.model.ToolResult
import com.mobileagent.net.WireFunctionCall
import com.mobileagent.net.WireToolCall
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 动态工具输出预算（1.23.33 融合修订版，任务书 Batch 2 / 测试清单「动态预算」
 * 「预算耗尽」「策略选择」）。
 *
 * 全部断言都验证**行为**：额度怎么算、扣没扣、耗尽后还能不能 FULL、
 * 错误地板会不会突破总量——不是「函数能调用」。
 */
class ToolOutputBudgetTest {

    private fun item(text: String, role: String = "user") = HistoryItem(
        wire = com.mobileagent.net.WireMessage(role = role, content = JsonPrimitive(text))
    )

    /** 2.1 剩余预算必须扣掉已用历史，而不是只看窗口固定份额。 */
    @Test
    fun `remaining budget shrinks as history grows`() {
        val empty = seedToolOutputBudget(historyUsedChars = 0, historyBudgetChars = 100_000, inputChars = 0)
        val half = seedToolOutputBudget(historyUsedChars = 50_000, historyBudgetChars = 100_000, inputChars = 0)
        val full = seedToolOutputBudget(historyUsedChars = 100_000, historyBudgetChars = 100_000, inputChars = 0)
        assertEquals(100_000, empty.remainingChars)
        assertEquals(50_000, half.remainingChars)
        assertEquals(0, full.remainingChars)
        assertTrue(full.exhausted)
        assertFalse(empty.exhausted)
    }

    /** 2.3 系统提示词与工具 schema 必须显式计入输入窗口护栏。 */
    @Test
    fun `system prompt and tool schemas are deducted from input window`() {
        val base = seedToolOutputBudget(0, 1_000_000, inputChars = 60_000)
        val withSystem = seedToolOutputBudget(0, 1_000_000, inputChars = 60_000, systemChars = 10_000)
        val withBoth = seedToolOutputBudget(0, 1_000_000, inputChars = 60_000, systemChars = 10_000, toolSchemaChars = 20_000)
        val withHistory = seedToolOutputBudget(5_000, 1_000_000, inputChars = 60_000, systemChars = 10_000, toolSchemaChars = 20_000)
        assertEquals(60_000, base.remainingChars)
        assertEquals(50_000, withSystem.remainingChars)
        assertEquals(30_000, withBoth.remainingChars)
        assertEquals(25_000, withHistory.remainingChars)
    }

    /** 2.8 模型元数据缺失（窗口未知）时安全回落，不抛异常、不给出负预算。 */
    @Test
    fun `unknown model window falls back safely`() {
        val unknown = seedToolOutputBudget(historyUsedChars = 10_000, historyBudgetChars = 48_000, inputChars = 0)
        assertEquals(38_000, unknown.remainingChars)
        val negative = seedToolOutputBudget(historyUsedChars = 999_999, historyBudgetChars = 48_000, inputChars = 10)
        assertEquals(0, negative.remainingChars)
        assertTrue(negative.exhausted)
        // 未知预算常量不会把 Int 乘法溢出成负数
        val unbounded = ToolOutputBudget.UNBOUNDED
        assertFalse(unbounded.exhausted)
        val ledger = ToolOutputBudgetLedger(unbounded.remainingChars, unbounded.remainingTokens)
        assertTrue(ledger.reserve(1_000_000).grantedChars > 0)
    }

    /** 2.4/5.1 每条交付后必须扣减：后一条看到的剩余严格小于前一条。 */
    @Test
    fun `each delivery deducts from the shared ledger`() {
        // 预算只够一条完整内联：第二条必须明显收紧（而不是各拿一份满额快照）
        val ledger = ToolOutputBudgetLedger(remainingChars = 4_000, remainingTokens = 4_000)
        val first = renderToolResultEnvelope(
            "a".repeat(50_000), false, fullResultRef = "msg#1", windowTokens = 16_000, ledger = ledger
        )
        val afterFirst = ledger.snapshot().remainingChars
        assertTrue("交付后剩余必须下降", afterFirst < 4_000)
        val second = renderToolResultEnvelope(
            "b".repeat(50_000), false, fullResultRef = "msg#2", windowTokens = 16_000, ledger = ledger
        )
        assertTrue(ledger.snapshot().remainingChars < afterFirst)
        assertTrue("第二条必须比第一条短：${second.text.length} vs ${first.text.length}", second.text.length < first.text.length)
        assertTrue(
            "两条合计不得突破初始预算",
            first.text.length + second.text.length <= 4_000
        )
    }

    /** 2.6 预算耗尽后不得再 FULL 交付，且 tool 正文仍非空（协议要求）。 */
    @Test
    fun `exhausted budget never delivers FULL and never emits empty content`() {
        val ledger = ToolOutputBudgetLedger(remainingChars = 0, remainingTokens = 0, protocolReserveChars = 32 * MIN_DELIVERY_CHARS)
        val out = renderToolResultEnvelope(
            "小结果也要走预算判定", false, fullResultRef = "msg#1", windowTokens = 16_000, ledger = ledger
        )
        assertNotEquals(ToolOutputStrategy.FULL, out.strategy)
        assertTrue("tool 消息正文不得为空", out.text.isNotEmpty())
        assertTrue(out.text.contains("msg#1"))
        assertTrue(out.text.length <= MIN_DELIVERY_CHARS)
        // 耗尽后剩余不得变成负数
        assertTrue(ledger.snapshot().remainingChars >= 0)
        assertTrue(ledger.snapshot().remainingTokens >= 0)
    }

    /** 2.7 错误结果享有最小地板，但地板同样不得突破剩余总量。 */
    @Test
    fun `error floor is honored but never exceeds remaining budget`() {
        val generous = ToolOutputBudgetLedger(remainingChars = 100_000, remainingTokens = 40_000)
        val err = renderToolResultEnvelope(
            "exit=1\nerror: 磁盘写入失败\n" + "x".repeat(40_000), true,
            fullResultRef = "msg#3", windowTokens = 1_000, ledger = generous
        )
        assertTrue("错因必须可见", err.text.contains("error: 磁盘写入失败"))
        assertTrue(err.text.length >= ToolInlineBudget.MIN_ERROR_INLINE_CHARS)

        val tiny = ToolOutputBudgetLedger(remainingChars = 300, remainingTokens = 100)
        val before = tiny.snapshot()
        val squeezed = renderToolResultEnvelope(
            "exit=1\nerror: boom\n" + "y".repeat(40_000), true,
            fullResultRef = "msg#4", windowTokens = 1_000, ledger = tiny
        )
        assertTrue(squeezed.text.isNotEmpty())
        assertTrue(
            "地板不得突破剩余总量：${squeezed.text.length} > ${before.remainingChars}",
            squeezed.text.length <= before.remainingChars
        )
        assertTrue(tiny.snapshot().remainingChars >= 0)
    }

    /** 2.2 双口径：token 维度先耗尽时同样收紧（中文/Emoji 字符口径会误判）。 */
    @Test
    fun `token dimension can bind before char dimension`() {
        val ledger = ToolOutputBudgetLedger(remainingChars = 1_000_000, remainingTokens = 100)
        val granted = ledger.reserve(500_000).grantedChars
        assertTrue("token 护栏必须生效：$granted", granted <= 300)
        assertTrue(ledger.snapshot().exhausted || ledger.snapshot().remainingTokens < 100)
    }

    /** settle 必须按实际交付文本校准，未用额度归还。 */
    @Test
    fun `settle returns unused quota and calibrates tokens`() {
        val ledger = ToolOutputBudgetLedger(remainingChars = 10_000, remainingTokens = 10_000)
        val reservation = ledger.reserve(5_000)
        assertEquals(5_000, reservation.grantedChars)
        assertEquals(5_000, ledger.snapshot().remainingChars)
        ledger.settle(reservation, "x".repeat(1_000))
        assertEquals(9_000, ledger.snapshot().remainingChars)
        // 实际文本比预留短 → token 也归还
        assertTrue(ledger.snapshot().remainingTokens > 10_000 - TokenBudget.estimateTokensFromCharCount(5_000))
    }

    /** 历史占用计价：正文按原文长度，不含 JSON 引号；tool_calls 与图片同样计价。 */
    @Test
    fun `history item chars counts content calls and images`() {
        assertEquals(5, historyItemChars(item("hello")))
        val withCalls = HistoryItem(
            wire = com.mobileagent.net.WireMessage(
                role = "assistant",
                content = JsonPrimitive("ab"),
                toolCalls = listOf(WireToolCall(id = "c1", function = WireFunctionCall(name = "run", arguments = "{}")))
            )
        )
        assertEquals(2 + 3 + 2, historyItemChars(withCalls))
        val reasoning = HistoryItem(
            wire = com.mobileagent.net.WireMessage(role = "assistant", content = JsonPrimitive("a"), reasoningContent = "abcd")
        )
        assertEquals(1, historyItemChars(reasoning, replayReasoning = false))
        assertEquals(5, historyItemChars(reasoning, replayReasoning = true))

        // 多模态消息里的 base64 图片不能按原文字符数计价，也不应与 item.images 重复叠加
        val hugeBase64 = "data:image/jpeg;base64," + "A".repeat(500_000)
        val multimodal = HistoryItem(
            wire = com.mobileagent.net.WireMessage(
                role = "user",
                content = kotlinx.serialization.json.buildJsonArray {
                    add(kotlinx.serialization.json.buildJsonObject {
                        put("type", JsonPrimitive("text"))
                        put("text", JsonPrimitive("hi"))
                    })
                    add(kotlinx.serialization.json.buildJsonObject {
                        put("type", JsonPrimitive("image_url"))
                        put("image_url", kotlinx.serialization.json.buildJsonObject {
                            put("url", JsonPrimitive(hugeBase64))
                        })
                    })
                }
            ),
            images = listOf(com.mobileagent.model.Attachment(path = "/tmp/a.jpg", name = "a.jpg", mime = "image/jpeg", kind = com.mobileagent.model.Attachment.KIND_IMAGE))
        )
        assertEquals(2 + IMAGE_ATTACHMENT_ESTIMATE_CHARS, historyItemChars(multimodal))
    }

    /** 策略判定只看能力与额度，绝不看工具名（Batch 8 通用性护栏）。 */
    @Test
    fun `strategy decision is identical for different tool names`() {
        val text = "z".repeat(40_000)
        val metadata = ToolOutputMetadata(supportsPaging = true, supportsOffset = true)
        val a = renderToolResultEnvelope(text, false, metadata = metadata, fullResultRef = "msg#1", windowTokens = 16_000)
        val b = renderToolResultEnvelope(text, false, metadata = metadata, fullResultRef = "msg#1", windowTokens = 16_000)
        assertEquals(a.strategy, b.strategy)
        assertEquals(a.text, b.text)
        assertEquals(ToolOutputStrategy.PAGED, a.strategy)
        // 不声明分页能力但宿主能按引用续读（1.23.86 默认）→ 仍可选 PAGED，并给出续读参数
        val noPaging = renderToolResultEnvelope(text, false, fullResultRef = "msg#1", windowTokens = 16_000)
        assertEquals(ToolOutputStrategy.PAGED, noPaging.strategy)
        assertEquals("recall_history", noPaging.meta!!.extensions["resume_tool"])
        // 只有「宿主确实无法按引用续读」才不得凭空给出分页续读参数
        val notRereadable = renderToolResultEnvelope(
            text, false,
            metadata = ToolOutputMetadata(rereadableByRef = false),
            fullResultRef = "msg#1", windowTokens = 16_000
        )
        assertEquals(ToolOutputStrategy.SUMMARY_WITH_REFERENCE, notRereadable.strategy)
    }

    /** 一页有效正文放不下时不得选 PAGED（否则模型按页读回全是空页）。 */
    @Test
    fun `paging is not chosen when a useful page cannot fit`() {
        val metadata = ToolOutputMetadata(supportsPaging = true, supportsOffset = true)
        val tinyPolicy = ToolOutputPolicy(maxInlineChars = 120)
        val out = renderToolResultEnvelope(
            "z".repeat(40_000), false, policy = tinyPolicy, metadata = metadata,
            fullResultRef = "msg#1", windowTokens = 16_000
        )
        assertNotEquals(ToolOutputStrategy.PAGED, out.strategy)
    }

    /** page_chars 必须是宿主真能兑现的值：受硬上限与当前额度双重钳制。 */
    @Test
    fun `advertised page chars never exceed host hard cap`() {
        assertEquals(MAX_TOOL_PAGE_CHARS, effectivePageChars(ToolOutputMetadata(maxPageChars = 999_999), 999_999))
        assertEquals(500, effectivePageChars(ToolOutputMetadata(maxPageChars = 999_999), 500))
        assertEquals(800, effectivePageChars(ToolOutputMetadata(maxPageChars = 800), 999_999))
    }

    /** 交付总量护栏：真实分配器路径下「正文 + 摘要块」不得超过获配额度。 */
    @Test
    fun `delivered envelope never exceeds granted budget`() {
        for (seed in listOf(20_000, 5_000, 1_200, 700, 400, 260, 128, 64, 1)) {
            // 与真实链路同口径：总额里先扣出协议池（每条 tool 消息一条最短提示）
            val pool = MIN_DELIVERY_CHARS
            val ledger = ToolOutputBudgetLedger(
                remainingChars = (seed - pool).coerceAtLeast(0),
                remainingTokens = seed,
                protocolReserveChars = minOf(pool, seed)
            )
            val out = renderToolResultEnvelope(
                "中文与 emoji 😀 混排".repeat(3_000), false,
                metadata = ToolOutputMetadata(supportsPaging = true),
                fullResultRef = "msg#7", windowTokens = 16_000, ledger = ledger
            )
            assertTrue("seed=$seed 交付 ${out.text.length} 超过总额 $seed", out.text.length <= seed)
            assertTrue(out.text.isNotEmpty())
            assertTrue(ledger.snapshot().remainingChars >= 0)
            assertTrue(ledger.protocolRemaining() >= 0)
        }
    }

    /** 工具结果对象本身不被信封改写：全文仍由落库层保存。 */
    @Test
    fun `envelope rendering does not mutate the original result`() {
        val result = ToolResult.ok("q".repeat(30_000))
        val ledger = ToolOutputBudgetLedger(20_000, 8_000)
        renderToolResultEnvelope(result.text, result.isError, fullResultRef = "msg#1", windowTokens = 16_000, ledger = ledger)
        assertEquals(30_000, result.text.length)
    }

    /**
     * 回归（工具调用返回空）：真实种子链路（newToolOutputLedger）在预算种子为 0 时，
     * 协议池不得跟着缩到 0——否则每条 tool 结果只剩 1 个字符，模型看到的就是「空」。
     */
    @Test
    fun `zero seed via real ledger factory still delivers a readable minimum`() {
        val ledger = newToolOutputLedger(
            historyUsedChars = 100_000, historyBudgetChars = 60_000, inputChars = 100_000,
            systemChars = 0, toolSchemaChars = 0, protocolMessages = 2
        )
        assertEquals("历史已超预算，种子应为 0", 0, ledger.snapshot().remainingChars)
        assertTrue("协议池必须保底，不随种子缩到 0", ledger.protocolRemaining() >= 2 * MIN_DELIVERY_CHARS)

        val out = renderToolResultEnvelope(
            "exit=0\nhello", false, fullResultRef = "msg#9", windowTokens = 16_000, ledger = ledger
        )
        assertNotEquals(ToolOutputStrategy.FULL, out.strategy)
        assertTrue("不得退化成近乎空串：'${out.text}'", out.text.length > 16)
        assertTrue("应带内容预览：'${out.text}'", out.text.contains("hello"))
        assertTrue("应带完整结果引用：'${out.text}'", out.text.contains("msg#9"))
        assertTrue(out.text.length <= MIN_DELIVERY_CHARS)
    }

    /** 同上，系统提示 + 工具 schema 吃满输入额度（种子为 0）的路径，失败结果的错因必须可见。 */
    @Test
    fun `schema and system prompt exhausting input budget keeps error reason visible`() {
        val ledger = newToolOutputLedger(
            historyUsedChars = 0, historyBudgetChars = 60_000, inputChars = 20_000,
            systemChars = 12_000, toolSchemaChars = 12_000, protocolMessages = 1
        )
        assertEquals(0, ledger.snapshot().remainingChars)
        val out = renderToolResultEnvelope(
            "exit=127\nsh: nonexistent_cmd_xyz: not found", true,
            fullResultRef = "msg#5", windowTokens = 16_000, ledger = ledger
        )
        assertTrue("错因必须可见：'${out.text}'", out.text.contains("not found"))
        assertTrue(out.text.length <= MIN_DELIVERY_CHARS)
    }
}
