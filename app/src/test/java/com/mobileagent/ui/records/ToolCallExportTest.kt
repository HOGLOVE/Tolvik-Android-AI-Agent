package com.mobileagent.ui.records

import com.mobileagent.data.db.ToolCallRecordRow
import com.mobileagent.model.ToolCallEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 工具调用记录导出的纯函数测试。
 *
 * 这些函数刻意不碰 Android（无 Context / R），所以能在 JVM 单测里直接跑：
 * 导出格式、摘要截断、决策来源映射三块一旦改坏，用户看到的就是错位的记录。
 */
class ToolCallExportTest {

    private fun row(
        id: Long = 1L,
        sessionId: Long = 10L,
        name: String = "read_file",
        ok: Boolean = true,
        decision: String = "auto_allow",
        argsJson: String = """{"path":"a.txt"}""",
        resultText: String = "ok",
        elapsedMs: Long = 12L,
        createdAt: Long = 1_700_000_000_000L
    ) = ToolCallRecordRow(
        call = ToolCallEntity(
            id = id,
            messageId = id * 10,
            name = name,
            argsJson = argsJson,
            resultText = resultText,
            ok = ok,
            elapsedMs = elapsedMs,
            createdAt = createdAt,
            decision = decision
        ),
        sessionId = sessionId
    )

    /** 导出函数吃的是导出态行（带会话标题），统一在这里补标题，避免每个用例重复。 */
    private fun exportRow(
        id: Long = 1L,
        sessionId: Long = 10L,
        name: String = "read_file",
        ok: Boolean = true,
        decision: String = "auto_allow",
        argsJson: String = """{"path":"a.txt"}""",
        resultText: String = "ok",
        elapsedMs: Long = 12L,
        createdAt: Long = 1_700_000_000_000L,
        sessionTitle: String = "会话 A"
    ): ToolCallExportRow = row(
        id = id,
        sessionId = sessionId,
        name = name,
        ok = ok,
        decision = decision,
        argsJson = argsJson,
        resultText = resultText,
        elapsedMs = elapsedMs,
        createdAt = createdAt
    ).toExportRow(sessionTitle)

    @Test
    fun summaryKeepsShortTextUntouched() {
        assertEquals("short", truncateToolCallSummary("short"))
    }

    @Test
    fun summaryFlattensNewlinesToSpaces() {
        assertEquals("a b", truncateToolCallSummary("a\nb"))
        assertEquals("a b", truncateToolCallSummary("  a\rb  "))
    }

    @Test
    fun summaryTruncatesBeyondLimitWithEllipsis() {
        val long = "x".repeat(TOOL_CALL_SUMMARY_LIMIT + 5)
        val out = truncateToolCallSummary(long)
        assertEquals(TOOL_CALL_SUMMARY_LIMIT + 1, out.length)
        assertTrue(out.endsWith("…"))
        assertEquals("x".repeat(TOOL_CALL_SUMMARY_LIMIT), out.dropLast(1))
    }

    @Test
    fun summaryKeepsTextExactlyAtLimit() {
        val exact = "y".repeat(TOOL_CALL_SUMMARY_LIMIT)
        assertEquals(exact, truncateToolCallSummary(exact))
    }

    @Test
    fun decisionMapsEveryKnownRawValue() {
        val expected = mapOf(
            "auto_allow" to ToolCallDecision.AUTO_ALLOW,
            "user_allow" to ToolCallDecision.USER_ALLOW,
            "session_allow" to ToolCallDecision.SESSION_ALLOW,
            "user_deny" to ToolCallDecision.USER_DENY,
            "auto_deny" to ToolCallDecision.AUTO_DENY,
            "ask" to ToolCallDecision.ASK,
            "unknown" to ToolCallDecision.UNKNOWN
        )
        expected.forEach { (raw, decision) ->
            assertEquals(decision, ToolCallDecision.from(raw))
        }
        // 6 种真实决策 + unknown 兜底，多一个少一个都说明枚举被改过
        assertEquals(7, ToolCallDecision.entries.size)
    }

    @Test
    fun decisionFallsBackToUnknownForDirtyValues() {
        assertEquals(ToolCallDecision.UNKNOWN, ToolCallDecision.from(null))
        assertEquals(ToolCallDecision.UNKNOWN, ToolCallDecision.from(""))
        assertEquals(ToolCallDecision.UNKNOWN, ToolCallDecision.from("ALLOW_ONCE"))
    }

    @Test
    fun filterAppliesSessionFailureAndKeywordTogether() {
        val rows = listOf(
            row(id = 1, sessionId = 10, name = "read_file", ok = true),
            row(id = 2, sessionId = 10, name = "write_file", ok = false),
            row(id = 3, sessionId = 20, name = "read_file", ok = false)
        )

        assertEquals(listOf(1L, 2L, 3L), filterToolCallRows(rows, null, false, "").map { it.call.id })
        assertEquals(listOf(2L, 3L), filterToolCallRows(rows, null, true, "").map { it.call.id })
        assertEquals(listOf(1L, 2L), filterToolCallRows(rows, 10L, false, "").map { it.call.id })
        assertEquals(listOf(2L), filterToolCallRows(rows, 10L, true, "write").map { it.call.id })
        // 关键字大小写不敏感、两端空格忽略
        assertEquals(listOf(2L), filterToolCallRows(rows, null, true, "  WRITE ").map { it.call.id })
        assertEquals(emptyList<Long>(), filterToolCallRows(rows, 20L, true, "write").map { it.call.id })
    }

    @Test
    fun exportRowCarriesSessionTitleAndFields() {
        val export = row(decision = "user_deny", ok = false).toExportRow("会话 A")
        assertEquals("会话 A", export.sessionTitle)
        assertEquals("read_file", export.name)
        assertEquals("user_deny", export.decision)
        assertEquals(false, export.ok)
        assertEquals(10L, export.sessionId)
    }

    @Test
    fun textExportContainsInjectedLabels() {
        val text = formatToolCallText(
            rows = listOf(exportRow(decision = "user_deny", ok = false)),
            header = "# header",
            formatTime = { "T$it" },
            decisionLabel = { decision -> "D:${decision.raw}" },
            okText = "OK",
            failText = "FAIL",
            argsLabel = "参数：",
            resultLabel = "结果："
        )

        assertTrue(text.startsWith("# header"))
        assertTrue(text.contains("read_file"))
        assertTrue(text.contains("FAIL"))
        assertTrue(text.contains("D:user_deny"))
        assertTrue(text.contains("T1700000000000"))
        assertTrue(text.contains("参数：{\"path\":\"a.txt\"}"))
        assertTrue(text.contains("结果：ok"))
    }

    @Test
    fun textExportTruncatesLongPayloads() {
        val longResult = "z".repeat(TOOL_CALL_SUMMARY_LIMIT + 50)
        val text = formatToolCallText(
            rows = listOf(exportRow(resultText = longResult)),
            header = "h",
            formatTime = { "" }
        )
        assertTrue(text.contains("…"))
        assertTrue(!text.contains(longResult))
    }

    @Test
    fun jsonEscapeHandlesSpecialCharacters() {
        assertEquals("a\\\"b", jsonEscape("a\"b"))
        assertEquals("a\\\\b", jsonEscape("a\\b"))
        assertEquals("a\\nb", jsonEscape("a\nb"))
        assertEquals("a\\tb", jsonEscape("a\tb"))
        assertEquals("\\u0001", jsonEscape("\u0001"))
    }

    @Test
    fun jsonExportHasStableShape() {
        val json = formatToolCallJson(listOf(exportRow()), exportedAt = "2026-10-27 12:00:00")

        assertTrue(json.contains("\"exportedAt\": \"2026-10-27 12:00:00\""))
        assertTrue(json.contains("\"count\": 1"))
        assertTrue(json.contains("\"name\": \"read_file\""))
        assertTrue(json.contains("\"decision\": \"auto_allow\""))
        assertTrue(json.contains("\"ok\": true"))
        assertTrue(json.trimEnd().endsWith("}"))
    }

    @Test
    fun jsonExportHandlesEmptyRows() {
        val json = formatToolCallJson(emptyList(), exportedAt = "t")
        assertTrue(json.contains("\"count\": 0"))
        assertTrue(json.contains("\"records\": ["))
    }
}
