package com.mobileagent.ui.records

import com.mobileagent.data.db.ToolCallRecordRow
import java.util.Locale

/**
 * 工具调用记录的导出 / 筛选 / 摘要纯函数。
 *
 * 刻意**不引用 Android**（没有 Context、没有 R）：文案资源映射留在 Screen 层，
 * 这里只产出「决策来源」枚举与稳定字符串，于是整个文件能在 JVM 单测里直接跑
 * （见 `app/src/test/java/com/mobileagent/ui/records/ToolCallExportTest.kt`）。
 */

/** 导出格式：纯文本（给人看）与 JSON（给脚本吃）。 */
enum class ToolCallExportFormat { TEXT, JSON }

/**
 * 决策来源。取值与 [com.mobileagent.model.ToolCallEntity.decision] 里的
 * `TOOL_DECISION_*` 常量一一对应；[UNKNOWN] 兜住 v27 及更早的历史行。
 */
enum class ToolCallDecision(val raw: String) {
    AUTO_ALLOW("auto_allow"),
    USER_ALLOW("user_allow"),
    SESSION_ALLOW("session_allow"),
    USER_DENY("user_deny"),
    AUTO_DENY("auto_deny"),
    ASK("ask"),
    UNKNOWN("unknown");

    companion object {
        /** 未知取值一律落到 [UNKNOWN]，绝不抛异常（旧库/手改库都可能出现脏值）。 */
        fun from(raw: String?): ToolCallDecision =
            entries.firstOrNull { it.raw == raw } ?: UNKNOWN
    }
}

/** 列表与导出共用的摘要长度上限（字符数）。 */
const val TOOL_CALL_SUMMARY_LIMIT = 200

/** 一条待导出的记录：与 Room 实体解耦，单测可直接构造。 */
data class ToolCallExportRow(
    val id: Long,
    val sessionId: Long,
    val sessionTitle: String,
    val createdAt: Long,
    val name: String,
    val ok: Boolean,
    val elapsedMs: Long,
    val decision: String,
    val argsJson: String,
    val resultText: String
)

/**
 * 摘要截断：先把换行压成空格（列表项里多行会把行高撑爆），再按 [limit] 截断并加省略号。
 * 参数与结果都走这一个函数，保证列表和导出看到的是同一份文本。
 */
fun truncateToolCallSummary(text: String, limit: Int = TOOL_CALL_SUMMARY_LIMIT): String {
    val trimmedStart = text.trimStart()
    if (trimmedStart.isEmpty()) return ""
    if (limit <= 0) return "…"
    if (trimmedStart.length <= limit) {
        return trimmedStart.replace('\n', ' ').replace('\r', ' ').trimEnd()
    }
    var hasMoreNonBlank = false
    for (i in limit until trimmedStart.length) {
        if (!trimmedStart[i].isWhitespace()) {
            hasMoreNonBlank = true
            break
        }
    }
    val prefix = trimmedStart.substring(0, limit).replace('\n', ' ').replace('\r', ' ')
    if (!hasMoreNonBlank) return prefix.trimEnd()
    val safe = if (prefix.isNotEmpty() && Character.isHighSurrogate(prefix.last())) {
        prefix.dropLast(1)
    } else {
        prefix
    }
    return safe + "…"
}

/** JSON 字符串转义（导出用；不引入序列化库，保持纯函数可测）。 */
fun jsonEscape(text: String): String = buildString(text.length + 8) {
    text.forEach { c ->
        when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (c.code < 0x20) {
                append(String.format(Locale.ROOT, "\\u%04x", c.code))
            } else {
                append(c)
            }
        }
    }
}

/** 记录行 → 导出行（会话标题由调用方查好传入，纯函数不碰数据库）。 */
fun ToolCallRecordRow.toExportRow(sessionTitle: String): ToolCallExportRow = ToolCallExportRow(
    id = call.id,
    sessionId = sessionId,
    sessionTitle = sessionTitle,
    createdAt = call.createdAt,
    name = call.name,
    ok = call.ok,
    elapsedMs = call.elapsedMs,
    decision = call.decision,
    argsJson = call.argsJson,
    resultText = call.resultText
)

/**
 * 记录筛选（纯函数）：会话、只看失败、工具名关键字三者取交集。
 *
 * 关键字对工具名做不区分大小写的包含匹配（记录里工具名都是 `read_file` 这种 ASCII，
 * 用 lowercase 足够，不走 Locale 敏感的比较）。
 */
fun filterToolCallRows(
    rows: List<ToolCallRecordRow>,
    sessionId: Long?,
    onlyFailed: Boolean,
    keyword: String
): List<ToolCallRecordRow> {
    val needle = keyword.trim().lowercase(Locale.ROOT)
    return rows.filter { row ->
        (sessionId == null || row.sessionId == sessionId) &&
            (!onlyFailed || !row.call.ok) &&
            (needle.isEmpty() || row.call.name.lowercase(Locale.ROOT).contains(needle))
    }
}

/**
 * 纯文本导出。
 *
 * 时间格式化、决策文案、成功/失败文案都由调用方注入：这里不持有 Context，
 * 也不硬编码任何用户可见文案（导出内容要跟随界面语言）。
 */
fun formatToolCallText(
    rows: List<ToolCallExportRow>,
    header: String,
    formatTime: (Long) -> String,
    decisionLabel: (ToolCallDecision) -> String = { it.raw },
    okText: String = "ok",
    failText: String = "failed",
    argsLabel: String = "args: ",
    resultLabel: String = "result: "
): String = buildString {
    appendLine(header)
    rows.forEachIndexed { index, row ->
        appendLine()
        append("[").append(index + 1).append("] ")
        append(formatTime(row.createdAt)).append(" | ")
        append(row.name).append(" | ")
        append(if (row.ok) okText else failText).append(" | ")
        append(row.elapsedMs).append("ms | ")
        append(decisionLabel(ToolCallDecision.from(row.decision)))
        if (row.sessionTitle.isNotBlank()) {
            append(" | ").append(row.sessionTitle)
        }
        appendLine()
        append("  ").append(argsLabel).append(truncateToolCallSummary(row.argsJson))
        appendLine()
        append("  ").append(resultLabel).append(truncateToolCallSummary(row.resultText))
        appendLine()
    }
}

/**
 * JSON 导出。时间用 epoch 毫秒原样输出（不本地化，脚本侧自己格式化），
 * 摘要同样截断到 200 字，避免一次导出几百 KB 的长工具输出。
 */
fun formatToolCallJson(
    rows: List<ToolCallExportRow>,
    exportedAt: String
): String = buildString {
    appendLine("{")
    append("  \"exportedAt\": \"").append(jsonEscape(exportedAt)).appendLine("\",")
    append("  \"count\": ").append(rows.size).appendLine(",")
    appendLine("  \"records\": [")
    rows.forEachIndexed { index, row ->
        append("    {\"id\": ").append(row.id)
        append(", \"sessionId\": ").append(row.sessionId)
        append(", \"sessionTitle\": \"").append(jsonEscape(row.sessionTitle)).append('"')
        append(", \"createdAt\": ").append(row.createdAt)
        append(", \"name\": \"").append(jsonEscape(row.name)).append('"')
        append(", \"ok\": ").append(row.ok)
        append(", \"elapsedMs\": ").append(row.elapsedMs)
        append(", \"decision\": \"").append(jsonEscape(row.decision)).append('"')
        append(", \"args\": \"").append(jsonEscape(truncateToolCallSummary(row.argsJson))).append('"')
        append(", \"result\": \"").append(jsonEscape(truncateToolCallSummary(row.resultText))).append('"')
        append('}')
        if (index != rows.lastIndex) append(',')
        appendLine()
    }
    appendLine("  ]")
    appendLine("}")
}
