package com.mobileagent.agent

import com.mobileagent.model.*
import com.mobileagent.net.WireMessage
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 预算裁剪的滞回（1.21.30 L1）回归用例。
 *
 * 滞回要解决的是「每追加一条消息，切点就往后漂一格」——供应商按最长公共前缀
 * 计费，切点持续移动会让缓存前缀反复落空。
 */
class HistoryTrimHysteresisTest {

    private fun item(role: String, text: String) =
        HistoryItem(wire = WireMessage(role = role, content = JsonPrimitive(text)))

    /** n 条各 [chars] 字符的 user 消息。 */
    private fun users(n: Int, chars: Int = 10): MutableList<HistoryItem> =
        (1..n).mapTo(mutableListOf()) { item(ROLE_USER, "u".repeat(chars)) }

    private fun entity(id: Long, chars: Int) = MessageEntity(
        id = id,
        sessionId = 1L,
        role = ROLE_USER,
        content = "x".repeat(chars),
        toolCallsJson = null,
        toolCallId = null,
        name = null,
        model = null,
        status = STATUS_OK,
        createdAt = id
    )

    // ---- trimHistoryItemsByBudget ----

    @Test
    fun `总量未越预算时整段保留而不是返回空列表`() {
        val items = users(10)
        // 修复前：total<=maxChars 不进裁剪循环，start 停在 items.size，
        // subList(size, size) 返回空列表 → 整段历史被静默丢掉。
        val trimmed = trimHistoryItemsByBudget(items, maxChars = 1_000)
        assertEquals("总量 100 字符远低于预算，必须原样返回", items, trimmed)
    }

    @Test
    fun `越预算时回落到水位而不是只丢刚越线的一条`() {
        val items = users(20, chars = 1_000)
        val floored = trimHistoryItemsByBudget(
            items, maxChars = 10_000, minRecentMessages = 1, floorChars = 3_000
        )
        val plain = trimHistoryItemsByBudget(
            items, maxChars = 10_000, minRecentMessages = 1
        )
        // 水位 3000 + 每条约 1000 字符 → 保留 3 条；
        // 无水位（floorChars 缺省）时退回旧语义，保留 10 条。
        assertEquals("传了水位就应裁到水位附近", 3, floored.size)
        assertEquals("未传水位时退回预算语义", 10, plain.size)
        assertTrue("水位必须真的切更多，否则切点仍会逐条漂移", floored.size < plain.size)
    }

    @Test
    fun `裁到水位后新增消息不再触发裁剪`() {
        val base = users(20, chars = 1_000)
        val floored = trimHistoryItemsByBudget(
            base, maxChars = 10_000, minRecentMessages = 1, floorChars = 3_000
        )
        // 3 条 × 1000 = 3000，再追加 6 条仍只有 9000，未越 10000 预算
        val grown = (floored + users(6, chars = 1_000)).toMutableList()
        val again = trimHistoryItemsByBudget(
            grown, maxChars = 10_000, minRecentMessages = 1, floorChars = 3_000
        )
        assertEquals("新增后仍在预算内，切点必须钉住不动", grown, again)
    }

    @Test
    fun `水位不合法时退回预算语义`() {
        val items = users(20, chars = 1_000)
        // floorChars >= maxChars 不构成滞回，按原语义处理，且不得抛异常
        val byBudget = trimHistoryItemsByBudget(
            items, maxChars = 10_000, minRecentMessages = 1, floorChars = 10_000
        )
        val plain = trimHistoryItemsByBudget(
            items, maxChars = 10_000, minRecentMessages = 1
        )
        assertEquals(plain, byBudget)
    }

    // ---- trimHistoryByBudget（MessageEntity 版本，同源缺陷） ----

    @Test
    fun `MessageEntity版 未越预算整段保留`() {
        val history = (1L..5L).map { entity(it, 10) }
        val trimmed = trimHistoryByBudget(history, maxChars = 1_000)
        assertEquals("未越预算必须原样返回", history, trimmed)
    }

    @Test
    fun `MessageEntity版 越预算回落到水位`() {
        val history = (1L..20L).map { entity(it, 1_000) }
        val floored = trimHistoryByBudget(history, 10_000, 1, floorChars = 3_000)
        val plain = trimHistoryByBudget(history, 10_000, 1)
        assertEquals(3, floored.size)
        assertEquals(10, plain.size)
    }
}
