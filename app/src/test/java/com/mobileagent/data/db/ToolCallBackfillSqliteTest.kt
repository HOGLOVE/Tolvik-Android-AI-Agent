package com.mobileagent.data.db

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet

/**
 * 工具调用结果回填的**真实 SQLite** 验证（1.23.46）。
 *
 * 1.23.45 把正文从 tool_calls 挪进 messages 一份，读取时用 COALESCE 子查询回填。
 * 这条链路有三个静默失败点，JVM 单测（内存替身）覆盖不到：
 *
 * 1. 旧行短路：升级前的记录 resultText 有值，必须原样返回；
 * 2. 空 id 串台：`toolCallId = ''` 且 resultText 为空时，子查询会撞上任意历史 tool 消息；
 * 3. 跨会话串台：本地生成的 call id（`call_read_file_0`）多会话重复，只按 id 匹配会读错会话。
 *
 * 测试直接执行 [ToolCallSql] 里的**同一份字符串**（DAO 的 @Query 引用同一常量），
 * 不存在「测试的 SQL 和线上 SQL 是两套」的口径问题。
 * Android 内置 SQLite 的具体实现仍以真机为准，这里验证的是 SQL 语义。
 */
class ToolCallBackfillSqliteTest {

    private lateinit var connection: Connection

    @Before
    fun setUp() {
        connection = DriverManager.getConnection("jdbc:sqlite::memory:")
        connection.createStatement().use { st ->
            st.executeUpdate(
                """
                CREATE TABLE messages (
                    id INTEGER PRIMARY KEY,
                    sessionId INTEGER NOT NULL,
                    role TEXT NOT NULL,
                    content TEXT NOT NULL,
                    toolCallsJson TEXT,
                    toolCallId TEXT NOT NULL DEFAULT '',
                    name TEXT,
                    model TEXT,
                    status TEXT,
                    attachmentsJson TEXT,
                    createdAt INTEGER NOT NULL
                )
                """.trimIndent()
            )
            st.executeUpdate(
                """
                CREATE TABLE tool_calls (
                    id INTEGER PRIMARY KEY,
                    messageId INTEGER NOT NULL,
                    name TEXT NOT NULL,
                    argsJson TEXT NOT NULL,
                    resultText TEXT NOT NULL DEFAULT '',
                    ok INTEGER NOT NULL,
                    elapsedMs INTEGER NOT NULL,
                    createdAt INTEGER NOT NULL,
                    decision TEXT NOT NULL DEFAULT 'unknown',
                    toolCallId TEXT NOT NULL DEFAULT ''
                )
                """.trimIndent()
            )
            // 32 版新增的索引：先建上，验证查询能在这套真实结构上跑通。
            st.executeUpdate(
                "CREATE INDEX index_messages_toolCallId ON messages (toolCallId)"
            )
        }
    }

    @After
    fun tearDown() {
        connection.close()
    }

    private fun message(
        id: Long,
        sessionId: Long,
        role: String,
        content: String,
        toolCallId: String = ""
    ) {
        connection.prepareStatement(
            "INSERT INTO messages(id, sessionId, role, content, toolCallId, createdAt) VALUES(?,?,?,?,?,?)"
        ).use {
            it.setLong(1, id)
            it.setLong(2, sessionId)
            it.setString(3, role)
            it.setString(4, content)
            it.setString(5, toolCallId)
            it.setLong(6, id * 10)
            it.executeUpdate()
        }
    }

    private fun toolCall(
        id: Long,
        messageId: Long,
        resultText: String,
        toolCallId: String
    ) {
        connection.prepareStatement(
            "INSERT INTO tool_calls(id, messageId, name, argsJson, resultText, ok, elapsedMs, createdAt, decision, toolCallId) VALUES(?,?,?,?,?,?,?,?,?,?)"
        ).use {
            it.setLong(1, id)
            it.setLong(2, messageId)
            it.setString(3, "read_file")
            it.setString(4, """{"path":"a.txt"}""")
            it.setString(5, resultText)
            it.setInt(6, 1)
            it.setLong(7, 12)
            it.setLong(8, id * 10)
            it.setString(9, "auto")
            it.setString(10, toolCallId)
            it.executeUpdate()
        }
    }

    /** 命名参数按出现顺序绑定（表名/列名里的冒号不会被误当成参数）。 */
    private fun <T> query(sql: String, params: Map<String, Any>, read: (ResultSet) -> T): T {
        val order = mutableListOf<Any>()
        val positional = Regex(":(\\w+)").replace(sql) { m ->
            order += params.getValue(m.groupValues[1])
            "?"
        }
        return connection.prepareStatement(positional).use { stmt ->
            order.forEachIndexed { i, v ->
                when (v) {
                    is Long -> stmt.setLong(i + 1, v)
                    is Int -> stmt.setInt(i + 1, v)
                    is String -> stmt.setString(i + 1, v)
                    else -> error("unsupported binding: $v")
                }
            }
            stmt.executeQuery().use(read)
        }
    }

    private fun byMessage(messageId: Long): List<String> = query(
        ToolCallSql.BY_MESSAGE, mapOf("messageId" to messageId)
    ) { rs ->
        buildList { while (rs.next()) add(rs.getString("resultText")) }
    }

    private fun bySession(sessionId: Long): List<String> = query(
        ToolCallSql.BY_SESSION, mapOf("sessionId" to sessionId)
    ) { rs ->
        buildList { while (rs.next()) add(rs.getString("resultText")) }
    }

    private fun recent(limit: Int): List<Pair<String, Long>> = query(
        ToolCallSql.RECENT_WITH_SESSION, mapOf("limit" to limit)
    ) { rs ->
        buildList { while (rs.next()) add(rs.getString("resultText") to rs.getLong("sessionId")) }
    }

    private fun all(): List<String> = query(ToolCallSql.ALL, emptyMap()) { rs ->
        buildList { while (rs.next()) add(rs.getString("resultText")) }
    }

    @Test
    fun `旧行有正文时直接用，不查消息表`() {
        // 升级前的数据：正文在 resultText，toolCallId 是空串
        message(id = 1, sessionId = 1, role = "tool", content = "不该被用到的老消息")
        message(id = 10, sessionId = 1, role = "assistant", content = "调用工具")
        toolCall(id = 1, messageId = 10, resultText = "历史输出", toolCallId = "")

        assertEquals(listOf("历史输出"), byMessage(10))
    }

    @Test
    fun `新行按 toolCallId 从 tool 消息回填`() {
        message(id = 10, sessionId = 1, role = "assistant", content = "调用工具")
        message(id = 11, sessionId = 1, role = "tool", content = "文件正文：hello", toolCallId = "call_a")
        toolCall(id = 1, messageId = 10, resultText = "", toolCallId = "call_a")

        assertEquals(listOf("文件正文：hello"), byMessage(10))
        assertEquals(listOf("文件正文：hello"), bySession(1))
        assertEquals(listOf("文件正文：hello"), all())
    }

    @Test
    fun `空 toolCallId 不许回填，避免撞上历史 tool 消息`() {
        // 老数据里 tool 消息的 toolCallId 全是空串：这条空行如果不设防，
        // 会读到「别人的输出」，界面上就是一条完全无关的工具结果。
        message(id = 1, sessionId = 1, role = "tool", content = "别人的输出", toolCallId = "")
        message(id = 10, sessionId = 1, role = "assistant", content = "调用工具")
        toolCall(id = 1, messageId = 10, resultText = "", toolCallId = "")

        assertEquals(listOf(""), byMessage(10))
    }

    @Test
    fun `跨会话同 toolCallId 只取本会话的正文`() {
        // 本地生成的 id（call_read_file_0）在多会话天然重复
        message(id = 10, sessionId = 1, role = "assistant", content = "会话1调用")
        message(id = 11, sessionId = 1, role = "tool", content = "会话1的输出", toolCallId = "call_read_file_0")
        message(id = 20, sessionId = 2, role = "assistant", content = "会话2调用")
        message(id = 21, sessionId = 2, role = "tool", content = "会话2的输出", toolCallId = "call_read_file_0")

        toolCall(id = 1, messageId = 10, resultText = "", toolCallId = "call_read_file_0")
        toolCall(id = 2, messageId = 20, resultText = "", toolCallId = "call_read_file_0")

        assertEquals(listOf("会话1的输出"), byMessage(10))
        assertEquals(listOf("会话2的输出"), byMessage(20))
        assertEquals(listOf("会话1的输出"), bySession(1))
        assertEquals(listOf("会话2的输出"), bySession(2))
    }

    @Test
    fun `记录页带回所属会话 id 且只回填本会话`() {
        message(id = 10, sessionId = 7, role = "assistant", content = "调用")
        message(id = 11, sessionId = 7, role = "tool", content = "输出七", toolCallId = "call_z")
        message(id = 20, sessionId = 8, role = "tool", content = "输出八", toolCallId = "call_z")
        toolCall(id = 1, messageId = 10, resultText = "", toolCallId = "call_z")

        assertEquals(listOf("输出七" to 7L), recent(10))
    }
}
