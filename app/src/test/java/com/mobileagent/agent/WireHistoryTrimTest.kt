package com.mobileagent.agent

import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.ROLE_TOOL
import com.mobileagent.model.ROLE_USER
import com.mobileagent.net.WireMessage
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 预算裁剪契约（1.20.4）：
 * 1. 返回值必须是**独立快照**——调用方（AgentRunner.executeToolCalls 末尾）的模式是
 *    `wireHistory.clear()` 后 `addAll(返回值)`。若返回 subList 视图，clear() 会令视图作废，
 *    addAll 抛 ConcurrentModificationException（1.20.3 真机堆栈实证，长会话触发裁剪时必炸）。
 * 2. 裁剪行为本身：保最近 N 条、切点不落在 tool 结果上。
 */
class WireHistoryTrimTest {

    private fun item(role: String, text: String) =
        HistoryItem(wire = WireMessage(role = role, content = JsonPrimitive(text)))

    /** n 条各 10 字符的 user 消息。 */
    private fun users(n: Int, text: String = "0123456789"): MutableList<HistoryItem> =
        (1..n).mapTo(mutableListOf()) { item(ROLE_USER, text) }

    @Test
    fun `返回值必须是独立快照_clear后addAll不炸`() {
        val wire = users(10) // 10 条 × 10 字符
        val trimmed = trimHistoryItemsByBudget(wire, maxChars = 30, minRecentMessages = 2)
        assertTrue(trimmed.size < wire.size) // 确认真的触发了裁剪分支（subList 路径）

        // 复现调用方模式：修复前这里是 ConcurrentModificationException
        wire.clear()
        wire.addAll(trimmed)
        assertEquals(trimmed, wire)
    }

    @Test
    fun `裁剪保住预算内最近的消息`() {
        val items = users(10)
        val trimmed = trimHistoryItemsByBudget(items, maxChars = 30, minRecentMessages = 2)
        assertEquals(3, trimmed.size)
        // 保留的是最后 3 条
        assertEquals(users(3), trimmed)
    }

    @Test
    fun `切点不落在tool结果上`() {
        // 末尾结构：user×8, assistant, tool, tool
        val items = users(8) +
            item(ROLE_ASSISTANT, "call") +
            item(ROLE_TOOL, "result-1") +
            item(ROLE_TOOL, "result-2")
        val trimmed = trimHistoryItemsByBudget(items, maxChars = 30, minRecentMessages = 2)
        // 窗口开头的孤儿 tool 会被接口拒收，切点必须退到 assistant 或更早
        assertTrue(trimmed.first().wire.role != ROLE_TOOL)
    }

    @Test
    fun `无需裁剪时返回同内容的独立列表`() {
        val items = users(3)
        val trimmed = trimHistoryItemsByBudget(items, maxChars = 1000, minRecentMessages = 2)
        assertEquals(items, trimmed)
        // 独立性：改原列表不影响返回值
        items.clear()
        assertEquals(3, trimmed.size)
    }

    @Test
    fun `思考过程也计入预算体积`() {
        // 正文 10 字、思考 100 字：不计思考就会被当成「很轻」而整批留下，
        // 实际线上请求体积静默超出预算。
        val heavy = (1..4).map {
            HistoryItem(
                wire = WireMessage(
                    role = ROLE_ASSISTANT,
                    content = JsonPrimitive("0123456789"),
                    reasoningContent = "x".repeat(100)
                )
            )
        }.toMutableList()

        val trimmed = trimHistoryItemsByBudget(heavy, maxChars = 200, minRecentMessages = 1)
        assertTrue("思考过程必须计入体积，否则不该裁到这里", trimmed.size < heavy.size)
    }

    @Test
    fun `关回传时思考过程不计入体积`() {
        // reasoningContent 为 null（回传开关关闭的常见形态）时体积应回到只算正文的口径
        val light = users(10)
        val trimmed = trimHistoryItemsByBudget(light, maxChars = 30, minRecentMessages = 2)
        assertEquals(3, trimmed.size)
    }

    // ---------- spillHistoryItemsToBudget：工具轮之间的「不裁头」压缩（1.21.13） ----------

    @Test
    fun `超预算时压缩老工具输出_条数与顺序不变`() {
        // 8 条 user 打底 + 一条 4 万字符的工具输出，末尾留一条 user 做「最近」
        val items = users(8) +
            item(ROLE_TOOL, "x".repeat(40_000)) +
            item(ROLE_USER, "now")
        val spilled = spillHistoryItemsToBudget(items, maxChars = 1_000, minRecentMessages = 1)
        assertNotNull("超预算时应优先压缩而不是裁头", spilled)
        spilled!!
        assertEquals("消息条数不得变化", items.size, spilled.size)
        assertEquals("角色顺序不得变化", items.map { it.wire.role }, spilled.map { it.wire.role })
        assertTrue("工具输出必须被压短", spilled[8].wire.content.toString().length < 40_000)
        // 幂等：同一历史再压一次应该已达标，返回 null 交回裁头（此时也无需裁）
        assertNull(spillHistoryItemsToBudget(spilled, maxChars = 1_000, minRecentMessages = 1))
    }

    @Test
    fun `不动最近 N 条里的工具输出`() {
        val items = mutableListOf(item(ROLE_TOOL, "x".repeat(40_000)), item(ROLE_TOOL, "y".repeat(40_000)))
        val spilled = spillHistoryItemsToBudget(items, maxChars = 30_000, minRecentMessages = 1)
        assertNotNull(spilled)
        spilled!!
        // 最近一条（index 1）必须原样；更老的才可压
        assertEquals(items[1].wire.content, spilled[1].wire.content)
        assertTrue(spilled[0].wire.content.toString().length < 40_000)
    }

    @Test
    fun `轮间 spill 不破坏错误行上下文`() {
        val failed = item(ROLE_TOOL, "exit=1\n" + "log\n".repeat(8_000) + "error: missing symbol Foo\n" + "tail\n".repeat(8_000))
        val items = users(8) + failed + item(ROLE_USER, "now")
        assertNull(spillHistoryItemsToBudget(items, maxChars = 1_000, minRecentMessages = 1))
    }

    @Test
    fun `轮间 spill 不破坏 PREFIX 文件片段`() {
        val fileItem = item(ROLE_TOOL, "x".repeat(40_000)).let { original ->
            HistoryItem(original.wire.copy(name = "read_file"), original.images)
        }
        val items = users(8) + fileItem + item(ROLE_USER, "now")
        val result = spillHistoryItemsToBudget(
            items,
            maxChars = 1_000,
            minRecentMessages = 1,
            outputPolicyFor = { name ->
                if (name == "read_file") ToolOutputPolicy(maxInlineChars = 18_000, clipMode = ToolOutputClipMode.PREFIX)
                else ToolOutputPolicy.DEFAULT
            }
        )
        assertNull("连续文件片段应保留给后续预算裁剪处理", result)
    }

    @Test
    fun `没有可压项时交回裁头`() {
        val items = users(5)
        assertNull(spillHistoryItemsToBudget(items, maxChars = 10, minRecentMessages = 1))
    }

    @Test
    fun `压完仍远超预算时交回裁头`() {
        // 大头是不可压缩的 user 正文：压完工具输出依旧超过 2 倍预算
        val items = mutableListOf(item(ROLE_TOOL, "x".repeat(40_000)), item(ROLE_USER, "y".repeat(50_000)))
        assertNull(spillHistoryItemsToBudget(items, maxChars = 1_000, minRecentMessages = 1))
    }

    // ---- 1.21.14 修复 #6：minRecentMessages <= 0 的越界防御 ----

    @Test
    fun `minRecentMessages为0时首条超预算不越界且返回非空`() {
        // 单条即超预算：修复前首轮就 break，start 停在 items.size，
        // 随后 while 访问 items[size] 抛 IndexOutOfBoundsException
        val items = mutableListOf(item(ROLE_USER, "z".repeat(5_000)))
        val trimmed = trimHistoryItemsByBudget(items, maxChars = 10, minRecentMessages = 0)
        assertTrue("至少要保留一条，不能返回空列表", trimmed.isNotEmpty())
        assertEquals(items, trimmed)
    }

    @Test
    fun `minRecentMessages为负时同样安全`() {
        val items = users(3) + item(ROLE_TOOL, "q".repeat(5_000))
        val trimmed = trimHistoryItemsByBudget(items, maxChars = 10, minRecentMessages = -1)
        assertTrue(trimmed.isNotEmpty())
        assertTrue(trimmed.size <= items.size)
    }

    // ---- 1.21.14 修复 #6b：spillHistoryItemsToBudget 的同源越界 ----

    @Test
    fun `spill在minRecentMessages为负时不越界`() {
        // 修复前 protectFrom = size - (-1) = size + 1，循环里 out[i] 访问到 out[size] 抛越界；
        // 这里全是不可压的 user 正文，保证循环不会中途因达标 break 而侥幸躲过
        val items = users(3)
        assertNull(
            "没有可压的工具输出时应交回裁头",
            spillHistoryItemsToBudget(items, maxChars = 10, minRecentMessages = -1)
        )
    }

    @Test
    fun `spill的minRecentMessages为0与1等价`() {
        val items = users(8) + item(ROLE_TOOL, "x".repeat(40_000)) + item(ROLE_USER, "now")
        val zero = spillHistoryItemsToBudget(items, maxChars = 1_000, minRecentMessages = 0)
        val one = spillHistoryItemsToBudget(items, maxChars = 1_000, minRecentMessages = 1)
        assertNotNull("该场景应压得动工具输出", one)
        assertEquals("0 应按下限 1 处理，结果与传 1 完全一致", one, zero)
    }

}
