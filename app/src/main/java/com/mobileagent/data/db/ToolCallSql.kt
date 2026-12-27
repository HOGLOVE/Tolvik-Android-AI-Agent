package com.mobileagent.data.db

/**
 * `tool_calls` 读取 SQL（1.23.46 抽出常量，供 DAO 与真实 SQLite 测试共用）。
 *
 * 背景：1.23.45 起正文只存 messages 一份——新行的 `resultText` 是空串，读取时按
 * `toolCallId` 回查 tool 消息。1.23.46 修了两处串台：
 *
 * 1. **空 id**：`toolCallId = ''` 的行如果 `resultText` 也是空，子查询会匹配到任意一条
 *    历史 tool 消息（老数据 toolCallId 全是空串），界面显示别人的输出。
 *    所以子查询必须带 `tool_calls.toolCallId <> ''`。
 * 2. **跨会话**：本地生成的 call id（`call_read_file_0` 这类）在多会话里天然重复，
 *    只按 id 匹配会读到别的会话的正文。所以子查询必须限定在本条记录所属会话内
 *    （用 messageId 反查 assistant 消息的 sessionId）。
 *
 * DAO 里**不能改回 `SELECT *`**：原样取列会把空串读出来，工具结果就是空白。
 */
internal object ToolCallSql {

    /**
     * 公共列清单（含 COALESCE 回填）。
     *
     * `NULLIF(resultText, '')` 为 NULL 时（新行/空行）才走子查询；旧行有正文时短路，
     * 一个子查询都不执行——升级后的历史记录读取成本与旧版一致。
     */
    private const val COLUMNS: String =
        "tool_calls.id, tool_calls.messageId, tool_calls.name, tool_calls.argsJson, " +
            "COALESCE(NULLIF(tool_calls.resultText, ''), " +
            "(SELECT m.content FROM messages m " +
            "WHERE m.toolCallId = tool_calls.toolCallId AND m.role = 'tool' " +
            "AND tool_calls.toolCallId <> '' " +
            "AND m.sessionId = (SELECT s.sessionId FROM messages s WHERE s.id = tool_calls.messageId) " +
            "LIMIT 1), '') AS resultText, " +
            "tool_calls.ok, tool_calls.elapsedMs, tool_calls.createdAt, tool_calls.decision, " +
            "tool_calls.toolCallId"

    /** 单条助手消息下的全部工具调用（气泡内联展示）。 */
    const val BY_MESSAGE: String =
        "SELECT $COLUMNS FROM tool_calls WHERE tool_calls.messageId = :messageId ORDER BY tool_calls.id ASC"

    private const val COLUMNS_JOINED: String =
        "tool_calls.id, tool_calls.messageId, tool_calls.name, tool_calls.argsJson, " +
            "COALESCE(NULLIF(tool_calls.resultText, ''), " +
            "(SELECT m.content FROM messages m " +
            "WHERE m.toolCallId = tool_calls.toolCallId AND m.role = 'tool' " +
            "AND tool_calls.toolCallId <> '' " +
            "AND m.sessionId = messages.sessionId " +
            "LIMIT 1), '') AS resultText, " +
            "tool_calls.ok, tool_calls.elapsedMs, tool_calls.createdAt, tool_calls.decision, " +
            "tool_calls.toolCallId"

    /** 整个会话的工具调用（会话恢复时重建工具卡片）。 */
    const val BY_SESSION: String =
        "SELECT $COLUMNS_JOINED FROM tool_calls " +
            "INNER JOIN messages ON tool_calls.messageId = messages.id " +
            "WHERE messages.sessionId = :sessionId ORDER BY tool_calls.id ASC"

    /** 全量（导出/备份）。 */
    const val ALL: String = "SELECT $COLUMNS FROM tool_calls ORDER BY tool_calls.id ASC"

    /** 记录页：最近 N 条 + 所属会话 id，倒序。 */
    const val RECENT_WITH_SESSION: String =
        "SELECT $COLUMNS_JOINED, messages.sessionId AS sessionId FROM tool_calls " +
            "INNER JOIN messages ON tool_calls.messageId = messages.id " +
            "ORDER BY tool_calls.id DESC LIMIT :limit"
}
