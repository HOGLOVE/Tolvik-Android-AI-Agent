package com.mobileagent.agent

import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.ROLE_TOOL
import com.mobileagent.model.ROLE_USER
import com.mobileagent.model.STATUS_ERROR
import com.mobileagent.model.STATUS_OK
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ContextTrimCoordinator 及其同文件纯函数的单测（1.23.93 补测）。
 *
 * 该文件此前零测试覆盖（全仓 import 引用数 0），而它决定「长会话回灌多少历史」——
 * 裁错的表现是模型静默失忆，不报错、只在回答质量上显形，正是最该用测试钉住的一类逻辑。
 *
 * 覆盖策略：只测**能严格推导**的确定性行为（预算派生、条数兜底、工具配对修复、
 * 超长截断、单条计价）。不测 [spillHistoryToBudget] / [trimHistoryByBudget] 的
 * 具体切点——它们依赖 wireCharCount 的完整加权与滞回水位，断言容易写成「抄实现」，
 * 只验证其对外契约（空输入 / 非正预算放行 / 不破坏工具配对）。
 */
class ContextTrimCoordinatorTest {

    private fun msg(
        role: String,
        content: String = "",
        toolCallsJson: String? = null,
        toolCallId: String? = null,
        name: String? = null,
        status: String = STATUS_OK,
        reasoningContent: String? = null
    ) = MessageEntity(
        sessionId = 1L,
        role = role,
        content = content,
        toolCallsJson = toolCallsJson,
        toolCallId = toolCallId,
        name = name,
        model = null,
        status = status,
        createdAt = 0L,
        reasoningContent = reasoningContent
    )

    // ---------- historyBudgetChars：字符预算派生 ----------

    /** 未配置上下文窗口（<=0）时退回 48_000，与派生改造前的行为逐字一致。 */
    @Test
    fun historyBudgetFallsBackWhenWindowUnset() {
        assertEquals(48_000, historyBudgetChars(0))
        assertEquals(48_000, historyBudgetChars(-1))
        // 未配置时 outputReserve 不影响结果
        assertEquals(48_000, historyBudgetChars(0, outputReserveTokens = 4096))
    }

    /** 预算 = (window - reserve) × 0.65 tokens，再按 5/2 换算字符，且钳在 [floor, 1_500_000]。 */
    @Test
    fun historyBudgetDerivesFromWindowMinusReserve() {
        // 200_000 窗口：200_000 × 0.65 = 130_000 tokens → 130_000 × 5 / 2 = 325_000
        assertEquals(325_000, historyBudgetChars(200_000))
        // 扣掉 8_000 输出预留：(200_000 - 8_000) × 0.65 = 124_800 → 124_800 × 5 / 2 = 312_000
        assertEquals(312_000, historyBudgetChars(200_000, 8_000))
    }

    /** 大窗口不得突破本地保护上限 1_500_000 字符。 */
    @Test
    fun historyBudgetIsCappedAtLocalMax() {
        assertEquals(LOCAL_HISTORY_MAX_CHARS, historyBudgetChars(10_000_000))
    }

    /** 小窗口的地板按真实输入额度走，不硬抬到 24_000——否则 8K 窗口下裁完仍然必超。 */
    @Test
    fun historyBudgetFloorFollowsRealInputAllowanceForSmallWindow() {
        // 8_000 窗口 × 0.65 = 5_200 → 13_000 字符；输入额度 8_000 → 20_000 字符
        // 地板取 min(24_000, 20_000) = 20_000，高于派生值 → 结果被抬到地板
        assertEquals(20_000, historyBudgetChars(8_000))
    }

    /** 永不返回 0：0 会被下游当成「未配置预算」而整段放行。 */
    @Test
    fun historyBudgetNeverReturnsZero() {
        assertTrue(historyBudgetChars(1) >= 1)
        assertTrue(historyBudgetChars(100, outputReserveTokens = 100) >= 1)
    }

    // ---------- strictestHistoryBudgetChars：多模型取最严 ----------

    /** 空列表退回 48_000（未知窗口按保守值）。 */
    @Test
    fun strictestBudgetFallsBackOnEmpty() {
        assertEquals(48_000, strictestHistoryBudgetChars(emptyList()))
    }

    /** 多候选模型时取最小预算，避免备用模型能力不足却沿用主模型的大窗口。 */
    @Test
    fun strictestBudgetPicksMinimumAcrossModels() {
        val budget = strictestHistoryBudgetChars(
            listOf(
                200_000 to 8_000,   // 312_000
                32_000 to 4_000     // (28_000 × 0.65)=18_200 → 45_500
            )
        )
        assertEquals(45_500, budget)
        // 单元素时就等于该元素的派生值
        assertEquals(325_000, strictestHistoryBudgetChars(listOf(200_000 to 0)))
    }

    // ---------- trimHistoryWindow：条数兜底 ----------

    /** 未超条数上限时原样返回（同一个列表实例，不做无谓复制）。 */
    @Test
    fun trimWindowReturnsSameListWhenUnderLimit() {
        val history = listOf(msg(ROLE_USER, "hi"), msg(ROLE_ASSISTANT, "yo"))
        assertEquals(history, trimHistoryWindow(history, maxMessages = 10))
    }

    /**
     * 超上限时保留尾部 N 条，N 取滞回水位而非满 maxMessages：
     * 超限后回落到 80% 水位（[historyWindowFloorMessages]，避免每轮滑窗 1 条清空前缀缓存）。
     * maxMessages = 3 → floor = 3 × 4 / 5 = 2，故尾部保留 m9、m10。
     */
    @Test
    fun trimWindowKeepsTail() {
        val history = (1..10).map { msg(ROLE_USER, "m$it") }
        val out = trimHistoryWindow(history, maxMessages = 3)
        assertEquals(2, out.size)
        assertEquals(listOf("m9", "m10"), out.map { it.content })
    }

    /**
     * 窗口开头的孤儿 tool 消息必须被丢弃：它的前导 assistant(tool_calls) 落在窗口外，
     * 直接回灌会被 OpenAI 兼容接口 400。
     */
    @Test
    fun trimWindowDropsLeadingOrphanToolMessages() {
        val history = listOf(
            msg(ROLE_USER, "u1"),
            msg(ROLE_ASSISTANT, "a1"),
            msg(ROLE_TOOL, "t1", toolCallId = "c1"),
            msg(ROLE_TOOL, "t2", toolCallId = "c2"),
            msg(ROLE_USER, "u2")
        )
        // 滞回水位 = 3 × 4 / 5 = 2 条 → 尾部是 [t2, u2]，开头 t2 是孤儿，应被丢弃
        val out = trimHistoryWindow(history, maxMessages = 3)
        assertEquals(listOf("u2"), out.map { it.content })
        assertTrue(out.none { it.role == ROLE_TOOL })
    }

    /** 窗口内全是 tool 消息时返回空列表，而不是把孤儿原样交出去。 */
    @Test
    fun trimWindowReturnsEmptyWhenAllTool() {
        val history = (1..5).map { msg(ROLE_TOOL, "t$it", toolCallId = "c$it") }
        assertTrue(trimHistoryWindow(history, maxMessages = 3).isEmpty())
    }

    /** 返回的是独立快照：改它不会影响传入的父列表。 */
    @Test
    fun trimWindowReturnsIndependentSnapshot() {
        val history = (1..10).map { msg(ROLE_USER, "m$it") }
        val out = trimHistoryWindow(history, maxMessages = 3)
        assertTrue(out !== history)
        assertEquals(10, history.size)
    }

    // ---------- trimHistoryByBudget：预算裁剪的对外契约 ----------

    /** 空历史与非正预算都原样放行，不抛异常。 */
    @Test
    fun trimByBudgetPassesThroughEmptyAndNonPositiveBudget() {
        val empty = emptyList<MessageEntity>()
        assertEquals(empty, trimHistoryByBudget(empty, maxChars = 100))
        val history = listOf(msg(ROLE_USER, "hi"))
        assertEquals(history, trimHistoryByBudget(history, maxChars = 0))
        assertEquals(history, trimHistoryByBudget(history, maxChars = -5))
    }

    /** 总长未越预算时整段保留——滞回的存在就是为了不逐条漂移切点、保住前缀缓存。 */
    @Test
    fun trimByBudgetKeepsEverythingWhenUnderBudget() {
        val history = listOf(
            msg(ROLE_USER, "short"),
            msg(ROLE_ASSISTANT, "reply")
        )
        assertEquals(history, trimHistoryByBudget(history, maxChars = 1_000_000))
    }

    /** 裁完后最近 minRecentMessages 条必须在（避免一条超长输出把上下文削成一条）。 */
    @Test
    fun trimByBudgetAlwaysKeepsRecentMessages() {
        val history = (1..10).map { msg(ROLE_USER, "x".repeat(1_000)) }
        val out = trimHistoryByBudget(history, maxChars = 100, minRecentMessages = 6)
        assertTrue("至少保留 6 条，实际 ${out.size}", out.size >= 6)
        assertEquals("最后一条必须保留", "x".repeat(1_000), out.last().content)
    }

    /** 切点不能落在 tool 结果上：若落在 tool，必须向前回退到带 tool_calls 的 assistant。 */
    @Test
    fun trimByBudgetNeverStartsOnOrphanToolMessage() {
        val history = listOf(
            msg(ROLE_USER, "u".repeat(2_000)),
            msg(ROLE_ASSISTANT, "a".repeat(2_000), toolCallsJson = """[{"id":"c1"}]"""),
            msg(ROLE_TOOL, "t".repeat(2_000), toolCallId = "c1"),
            msg(ROLE_USER, "recent")
        )
        val out = trimHistoryByBudget(history, maxChars = 3_000, minRecentMessages = 1)
        assertTrue("裁完不能以孤儿 tool 开头", out.first().role != ROLE_TOOL)
    }

    // ---------- spillHistoryToBudget：压缩分支的对外契约 ----------

    /** 不需要压缩 / 非法输入时返回 null，让调用方回落到裁头逻辑。 */
    @Test
    fun spillReturnsNullWhenNoCompressionNeeded() {
        assertNull(spillHistoryToBudget(emptyList(), maxChars = 100))
        val history = listOf(msg(ROLE_USER, "hi"))
        assertNull(spillHistoryToBudget(history, maxChars = 0))
        assertNull(spillHistoryToBudget(history, maxChars = 1_000_000))
    }

    /** 错误状态的工具结果不能被压缩（错误信息本身就是结论，压了模型无法自查）。 */
    @Test
    fun spillNeverCompressesErrorToolResults() {
        val history = listOf(
            msg(ROLE_TOOL, "E".repeat(10_000), toolCallId = "c1", status = STATUS_ERROR)
        ) + (1..6).map { msg(ROLE_USER, "recent$it") }
        // 最近 6 条受保护，第 0 条是 error → 没有可压项 → 返回 null
        assertNull(spillHistoryToBudget(history, maxChars = 100, minRecentMessages = 6))
    }

    /** 最近 minRecentMessages 条一律不动：那是本轮正在用的工具结果。 */
    @Test
    fun spillProtectsRecentMessages() {
        val history = (1..8).map { msg(ROLE_TOOL, "T".repeat(5_000), toolCallId = "c$it") }
        val out = spillHistoryToBudget(history, maxChars = 1_000, minRecentMessages = 6)
        // 要么不压（null），要么压完后最后 6 条内容原样
        out?.let { result ->
            (2..7).forEach { i ->
                assertEquals("第 $i 条属于最近 6 条，不应被压", "T".repeat(5_000), result[i].content)
            }
        }
    }

    // ---------- wireCharCount：单条回灌计价 ----------

    /** 普通消息按正文长度计价。 */
    @Test
    fun wireCharCountCountsPlainContent() {
        assertEquals(5, wireCharCount(msg(ROLE_USER, "hello")))
    }

    /** 思考过程只在 replayReasoning=true 时计价，否则会按超出实际发送量的体积扣预算。 */
    @Test
    fun wireCharCountCountsReasoningOnlyWhenReplayed() {
        val m = msg(ROLE_ASSISTANT, "answer", reasoningContent = "thinking...")
        assertEquals("answer".length, wireCharCount(m, replayReasoning = false))
        assertEquals("answer".length + "thinking...".length, wireCharCount(m, replayReasoning = true))
    }

    /** tool_calls 的 JSON 同样要计入回灌体积。 */
    @Test
    fun wireCharCountIncludesToolCallsJson() {
        val calls = """[{"id":"c1","type":"function"}]"""
        val m = msg(ROLE_ASSISTANT, "ok", toolCallsJson = calls)
        assertEquals("ok".length + calls.length, wireCharCount(m))
    }

    /** 非 user 消息不计附件体积；user 消息才展开计价。 */
    @Test
    fun wireCharCountCountsAttachmentsOnlyForUser() {
        val m = msg(ROLE_ASSISTANT, "abc")
        assertEquals(3, wireCharCount(m))
        // attachmentsJson 为 null 时不额外计入
        assertEquals(3, wireCharCount(msg(ROLE_USER, "abc")))
    }

    // ---------- clipToolOutput：超长工具输出首尾截断 ----------

    /** 未超过 head+tail 时原样返回，不加省略标记。 */
    @Test
    fun clipKeepsShortOutputIntact() {
        val short = "x".repeat(TOOL_OUTPUT_HEAD_CHARS + TOOL_OUTPUT_TAIL_CHARS)
        assertEquals(short, clipToolOutput(short))
    }

    /** 超长时保留头 head 字符与尾 tail 字符，中间用省略标记替换，且标记里写明省略了多少字符。 */
    @Test
    fun clipKeepsHeadAndTailWithOmittedCount() {
        val content = "H".repeat(TOOL_OUTPUT_HEAD_CHARS) + "M".repeat(1_000) + "T".repeat(TOOL_OUTPUT_TAIL_CHARS)
        val out = clipToolOutput(content)
        assertTrue(out.startsWith("H".repeat(TOOL_OUTPUT_HEAD_CHARS)))
        assertTrue(out.endsWith("T".repeat(TOOL_OUTPUT_TAIL_CHARS)))
        assertTrue("必须写明省略字符数", out.contains("已省略 1000 字符"))
        assertTrue("结果应短于原文", out.length < content.length)
    }

    /** 负数 head/tail 视为「不截断」直接放行，而不是算出越界下标。 */
    @Test
    fun clipPassesThroughOnNegativeBounds() {
        val content = "y".repeat(10_000)
        assertEquals(content, clipToolOutput(content, head = -1))
        assertEquals(content, clipToolOutput(content, head = 10, tail = -1))
    }

    /** 默认额度即 2000 头 + 500 尾，改动常量时这条会红，提醒同步注释口径。 */
    @Test
    fun clipDefaultBoundsAreHead2000Tail500() {
        assertEquals(2_000, TOOL_OUTPUT_HEAD_CHARS)
        assertEquals(500, TOOL_OUTPUT_TAIL_CHARS)
    }

    // ---------- 常量不变式 ----------

    /**
     * 压缩阈值必须小于回灌预算，否则「先摘要、后裁剪」失效——
     * 被预算先砍掉的部分永远进不了摘要，等于直接丢历史。
     */
    @Test
    fun compressThresholdIsBelowHistoryBudget() {
        assertTrue(
            "压缩阈值(${ContextCompressor.DEFAULT_THRESHOLD_CHARS}) 必须小于默认预算($MAX_HISTORY_CHARS)",
            ContextCompressor.DEFAULT_THRESHOLD_CHARS < MAX_HISTORY_CHARS
        )
    }

    /** 条数兜底上限要足够大：40 条在工具密集会话里只覆盖 2~3 轮。 */
    @Test
    fun messageCapIsGenerousEnoughForToolHeavySessions() {
        assertTrue("条数上限应远大于 40", MAX_HISTORY_MESSAGES >= 100)
        assertTrue("最近消息保留下限应大于 0", MIN_RECENT_MESSAGES > 0)
    }
}
