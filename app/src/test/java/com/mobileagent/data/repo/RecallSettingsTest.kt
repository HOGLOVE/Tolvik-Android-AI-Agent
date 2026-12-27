package com.mobileagent.data.repo

import com.mobileagent.model.MEMORY_FACT
import com.mobileagent.model.MEMORY_OTHER
import com.mobileagent.model.MEMORY_PREF
import com.mobileagent.model.MEMORY_PROJECT
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecallSettingsTest {

    // ---- normalizeOrder ----

    @Test
    fun `normalizeOrder 补全缺失类别并保留用户顺序`() {
        val got = RecallSettings.normalizeOrder(listOf(MEMORY_PROJECT, MEMORY_PREF))
        assertEquals(listOf(MEMORY_PROJECT, MEMORY_PREF, MEMORY_FACT, MEMORY_OTHER), got)
    }

    @Test
    fun `normalizeOrder 丢弃未知类别与重复项`() {
        val got = RecallSettings.normalizeOrder(listOf("  ", MEMORY_FACT, MEMORY_FACT, "nope"))
        // 用户显式给的顺序优先（fact 在前），其余按默认顺序补齐
        assertEquals(listOf(MEMORY_FACT, MEMORY_PREF, MEMORY_PROJECT, MEMORY_OTHER), got)
        assertEquals(4, got.size)
    }

    @Test
    fun `normalizeOrder 空输入退回默认顺序`() {
        assertEquals(listOf(MEMORY_PREF, MEMORY_FACT, MEMORY_PROJECT, MEMORY_OTHER), RecallSettings.normalizeOrder(emptyList()))
    }

    // ---- move ----

    @Test
    fun `move 上移下移各一步`() {
        val base = RecallSettings.DEFAULT_ORDER
        assertEquals(
            listOf(MEMORY_FACT, MEMORY_PREF, MEMORY_PROJECT, MEMORY_OTHER),
            RecallSettings.move(base, MEMORY_FACT, -1)
        )
        assertEquals(
            listOf(MEMORY_FACT, MEMORY_PREF, MEMORY_PROJECT, MEMORY_OTHER),
            RecallSettings.move(base, MEMORY_PREF, 1)
        )
    }

    @Test
    fun `move 越界时原样返回`() {
        val base = RecallSettings.DEFAULT_ORDER
        assertEquals(base, RecallSettings.move(base, MEMORY_PREF, -1))
        assertEquals(base, RecallSettings.move(base, MEMORY_OTHER, 1))
    }

    @Test
    fun `move 未知类别不改动列表`() {
        val base = RecallSettings.DEFAULT_ORDER
        assertEquals(base, RecallSettings.move(base, "nope", -1))
    }

    // ---- parseTriggers ----

    @Test
    fun `parseTriggers 解析中英文冒号与多种词分隔符`() {
        val result = RecallSettings.parseTriggers(
            """
            pref: 简洁、详细
            fact：BusyBox, busybox

            # 这行是注释
            project: Tolvik
            """.trimIndent()
        )
        assertTrue(result.isSuccess)
        val map = result.getOrThrow()
        assertEquals(listOf("简洁", "详细"), map[MEMORY_PREF])
        assertEquals(listOf("BusyBox", "busybox"), map[MEMORY_FACT])
        assertEquals(listOf("Tolvik"), map[MEMORY_PROJECT])
        assertEquals(null, map[MEMORY_OTHER])
    }

    @Test
    fun `parseTriggers 同一类别跨多行合并并去重`() {
        val map = RecallSettings.parseTriggers("pref: a\npref: b、a").getOrThrow()
        assertEquals(listOf("a", "b"), map[MEMORY_PREF])
    }

    @Test
    fun `parseTriggers 缺冒号时报行号`() {
        val error = RecallSettings.parseTriggers("pref 简洁").exceptionOrNull()
        assertTrue(error is TriggerParseError)
        assertEquals(1, (error as TriggerParseError).lineNo)
        assertEquals(TriggerErrorKind.FORMAT, error.kind)
    }

    @Test
    fun `parseTriggers 冒号后没有词时报格式错`() {
        val error = RecallSettings.parseTriggers("\n\npref:").exceptionOrNull() as TriggerParseError
        assertEquals(3, error.lineNo)
        assertEquals(TriggerErrorKind.FORMAT, error.kind)
    }

    @Test
    fun `parseTriggers 未知类别带上类别名与行号`() {
        val error = RecallSettings.parseTriggers("pref: a\nnope: b").exceptionOrNull() as TriggerParseError
        assertEquals(2, error.lineNo)
        assertEquals(TriggerErrorKind.UNKNOWN_CATEGORY, error.kind)
        assertEquals("nope", error.category)
    }

    @Test
    fun `parseTriggers 空文本得到空映射`() {
        assertTrue(RecallSettings.parseTriggers("   \n\n  ").getOrThrow().isEmpty())
    }

    @Test
    fun `parseTriggers 超长词被截断到上限`() {
        val long = "x".repeat(RecallSettings.MAX_TRIGGER_WORD_CHARS + 10)
        val map = RecallSettings.parseTriggers("pref: $long").getOrThrow()
        assertEquals(RecallSettings.MAX_TRIGGER_WORD_CHARS, map.getValue(MEMORY_PREF).single().length)
    }

    // ---- formatTriggers / withTrigger ----

    @Test
    fun `formatTriggers 与 parseTriggers 互逆`() {
        val text = "pref: 简洁、详细\nproject: Tolvik"
        val parsed = RecallSettings.parseTriggers(text).getOrThrow()
        assertEquals(text, RecallSettings.formatTriggers(parsed))
    }

    @Test
    fun `formatTriggers 跳过空类别`() {
        assertEquals(
            "fact: BusyBox",
            RecallSettings.formatTriggers(mapOf(MEMORY_PREF to emptyList(), MEMORY_FACT to listOf("BusyBox")))
        )
    }

    @Test
    fun `withTrigger 追加不覆盖已有词且去重`() {
        val base = mapOf(MEMORY_PREF to listOf("简洁"))
        assertEquals(listOf("简洁", "详细"), RecallSettings.withTrigger(base, MEMORY_PREF, " 详细 ").getValue(MEMORY_PREF))
        assertEquals(base, RecallSettings.withTrigger(base, MEMORY_PREF, "简洁"))
    }

    @Test
    fun `withTrigger 忽略空词与未知类别`() {
        val base = mapOf(MEMORY_PREF to listOf("简洁"))
        assertEquals(base, RecallSettings.withTrigger(base, MEMORY_PREF, "   "))
        assertEquals(base, RecallSettings.withTrigger(base, "nope", "x"))
    }
}
