package com.mobileagent.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.OnConflictStrategy
import kotlinx.coroutines.flow.Flow


/**
 * 工具调用记录的读写。
 *
 * 1.23.45 起正文只存 messages 一份：新增行 `resultText` 为空串，读取时用
 * COALESCE 按 `toolCallId` 回查 tool 消息（见每条查询里的子查询）。
 * 旧行无需迁移正文——它们的 `resultText` 仍有值，NULLIF 会跳过子查询直接用旧值。
 * 因此这里的查询**不能改回 `SELECT *`**：原样取列会把空串读出来，界面上工具结果就空了。
 */
@Dao
interface ToolCallDao {

    @Query(ToolCallSql.BY_MESSAGE)
    fun observeByMessage(messageId: Long): Flow<List<com.mobileagent.model.ToolCallEntity>>

    @Query(ToolCallSql.BY_SESSION)
    fun observeBySession(sessionId: Long): Flow<List<com.mobileagent.model.ToolCallEntity>>

    @Insert
    suspend fun insert(call: com.mobileagent.model.ToolCallEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(calls: List<com.mobileagent.model.ToolCallEntity>)

    @Query(ToolCallSql.ALL)
    suspend fun all(): List<com.mobileagent.model.ToolCallEntity>

    @Query("DELETE FROM tool_calls")
    suspend fun clear()

    /**
     * 工具调用记录页用：最近的记录 + 所属会话 id，倒序（最新在上）。
     *
     * 带 LIMIT 是因为记录会随使用无限增长，一次性读全表在万级行时会明显卡住首屏；
     * 界面据此只展示最近 [limit] 条（筛选与导出都在这一批里做，见 ToolCallRecordsViewModel）。
     */
    @Query(ToolCallSql.RECENT_WITH_SESSION)
    fun observeRecentWithSession(limit: Int): Flow<List<ToolCallRecordRow>>

    /** 清空当前筛选范围：按 id 批量删（SQLite 单条语句变量数有限，调用方分批）。 */
    @Query("DELETE FROM tool_calls WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<Long>): Int

    /** 删除指定会话名下所有消息关联的工具调用记录（必须在删 messages 之前调用）。 */
    @Query("DELETE FROM tool_calls WHERE messageId IN (SELECT id FROM messages WHERE sessionId IN (:sessionIds))")
    suspend fun deleteBySessionIds(sessionIds: List<Long>): Int

    /** 删除指定会话中晚于某条消息关联的工具调用记录（必须在删 messages 之前调用）。 */
    @Query("DELETE FROM tool_calls WHERE messageId IN (SELECT id FROM messages WHERE sessionId = :sessionId AND id > :messageId)")
    suspend fun deleteAfterMessage(sessionId: Long, messageId: Long): Int

    /** 删除指定会话中从某条消息起（含）关联的工具调用记录（必须在删 messages 之前调用）。 */
    @Query("DELETE FROM tool_calls WHERE messageId IN (SELECT id FROM messages WHERE sessionId = :sessionId AND id >= :messageId)")
    suspend fun deleteFromMessage(sessionId: Long, messageId: Long): Int

    /** 清理存量孤儿工具调用记录（对应消息已不存在）。 */
    @Query("DELETE FROM tool_calls WHERE messageId NOT IN (SELECT id FROM messages)")
    suspend fun deleteOrphans(): Int
}
