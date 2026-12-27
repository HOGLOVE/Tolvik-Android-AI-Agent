package com.mobileagent.data.db

import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.SessionEntity
import androidx.room.OnConflictStrategy
import kotlinx.coroutines.flow.Flow


@Dao
interface MessageDao {

    @Query("SELECT * FROM messages WHERE sessionId = :sessionId ORDER BY createdAt ASC, id ASC")
    fun observeBySession(sessionId: Long): Flow<List<MessageEntity>>

    /** 只取最近 N 条（内部倒序取 N 条后再按时间正序返回）。 */
    @Query(
        "SELECT * FROM (SELECT * FROM messages WHERE sessionId = :sessionId " +
            "ORDER BY createdAt DESC, id DESC LIMIT :limit) ORDER BY createdAt ASC, id ASC"
    )
    fun observeRecent(sessionId: Long, limit: Int): Flow<List<MessageEntity>>

    /**
     * 会话导出用的受界分页读取：按 (createdAt,id) 正序，取游标 [afterId] 之后的最多 [limit] 条。
     * afterId=0 表示从头开始；[afterId] 必须是上一页最后一条的 id。只用于导出，不加载整会话进内存。
     */
    @Query(
        "SELECT * FROM messages WHERE sessionId = :sessionId AND " +
            "(:afterId <= 0 OR " +
            "createdAt > (SELECT createdAt FROM messages WHERE id = :afterId) OR " +
            "(createdAt = (SELECT createdAt FROM messages WHERE id = :afterId) AND id > :afterId)) " +
            "ORDER BY createdAt ASC, id ASC LIMIT :limit"
    )
    suspend fun bySessionPage(sessionId: Long, afterId: Long, limit: Int): List<MessageEntity>

    /**
     * 按 (createdAt, id) 复合游标分页读取：不依赖子查询回查游标行，
     * 即使翻页期间上一页最后一条消息被并发删除也不会导致后续页被静默截断。
     */
    @Query(
        "SELECT * FROM messages WHERE sessionId = :sessionId AND " +
            "(:afterId <= 0 OR createdAt > :afterCreatedAt OR (createdAt = :afterCreatedAt AND id > :afterId)) " +
            "ORDER BY createdAt ASC, id ASC LIMIT :limit"
    )
    suspend fun bySessionPageAfter(
        sessionId: Long,
        afterCreatedAt: Long,
        afterId: Long,
        limit: Int
    ): List<MessageEntity>

    @Query("SELECT COUNT(*) FROM messages WHERE sessionId = :sessionId")
    suspend fun countBySession(sessionId: Long): Int

    /** 排在给定消息之后（按 createdAt,id）的条数；用于按目标消息开窗口。 */
    @Query(
        "SELECT COUNT(*) FROM messages WHERE sessionId = :sessionId AND " +
            "(createdAt > :createdAt OR (createdAt = :createdAt AND id > :id))"
    )
    suspend fun countAfter(sessionId: Long, createdAt: Long, id: Long): Int

    @Query("SELECT * FROM messages ORDER BY id ASC")
    suspend fun all(): List<MessageEntity>

    @Query("DELETE FROM messages")
    suspend fun clear()

    @Query("SELECT * FROM messages WHERE sessionId = :sessionId ORDER BY createdAt ASC, id ASC")
    suspend fun bySession(sessionId: Long): List<MessageEntity>

    /**
     * 最近 [limit] 条消息（1.23.42 读放大改造）。
     *
     * 请求历史只需要「窗口内的尾部」：更早的消息要么已被 [SessionEntity.contextSummary] 摘要，
     * 要么本来就在预算裁剪之外。全量读会让一个 5,000 条的会话每次发消息都反序列化整表。
     * 子查询先倒序取 N 条再正序回排，走 (sessionId, createdAt, id) 复合索引。
     */
    @Query(
        "SELECT * FROM (SELECT * FROM messages WHERE sessionId = :sessionId " +
            "ORDER BY createdAt DESC, id DESC LIMIT :limit) ORDER BY createdAt ASC, id ASC"
    )
    suspend fun bySessionRecent(sessionId: Long, limit: Int): List<MessageEntity>

    /**
     * 会话累计 token（1.23.42）。原先在 Kotlin 侧对 bySession 全量 sumOf，
     * 每轮预算闸门都要把整会话读进内存；改为 SQL 聚合，一次扫描只回一个标量。
     * 供应商不返回 usage 时两列为 null，COALESCE 后按 0 计。
     */
    @Query(
        "SELECT COALESCE(SUM(COALESCE(promptTokens, 0) + COALESCE(completionTokens, 0)), 0) " +
            "FROM messages WHERE sessionId = :sessionId"
    )
    suspend fun sumTokensBySession(sessionId: Long): Long

    /**
     * 最后一个助手消息的正文。SQL 侧取一条，避免把整会话读进内存再过滤。
     */
    @Query(
        "SELECT content FROM messages WHERE sessionId = :sessionId AND role = :role " +
            "ORDER BY createdAt DESC, id DESC LIMIT 1"
    )
    suspend fun lastContentByRole(sessionId: Long, role: String): String?

    /**
     * 最后一个助手消息的状态（`ok` / `error` / `streaming`）。
     * 供定时任务判断成败：之前靠正文是否以「请求失败」开头判断，切到英文文案就失效。
     */
    @Query(
        "SELECT status FROM messages WHERE sessionId = :sessionId AND role = :role " +
            "ORDER BY createdAt DESC, id DESC LIMIT 1"
    )
    suspend fun lastStatusByRole(sessionId: Long, role: String): String?

    /**
     * 给定消息之前的最后一条用户消息。同样在 SQL 侧收口，避免整会话过滤。
     */
    @Query(
        "SELECT * FROM messages WHERE sessionId = :sessionId AND role = :role AND id < :messageId " +
            "ORDER BY createdAt DESC, id DESC LIMIT 1"
    )
    suspend fun lastByRoleBefore(sessionId: Long, role: String, messageId: Long): MessageEntity?

    @Query("SELECT * FROM messages WHERE id = :id")
    suspend fun findById(id: Long): MessageEntity?

    /**
     * 分页续读元数据（1.23.33 融合修订版，任务书 Batch 3.2 / Batch 4.7）。
     * 只取标量，不取正文：会话归属校验必须在读取正文之前完成。
     */
    @Query(ToolResultPagingSql.CONTENT_META)
    suspend fun contentMeta(id: Long): MessageContentMeta?

    /** 前 [cpCount] 个码点的 UTF-16 长度；SQL 侧绑定会话，跨会话返回 null。 */
    @Query(ToolResultPagingSql.PREFIX_UTF16_LENGTH)
    suspend fun prefixUtf16Length(id: Long, sessionId: Long, cpCount: Int): Int?

    /**
     * 存储层范围读取：从第 [startCp]（1-based）个码点起取 [cpCount] 个码点。
     * SQL 侧绑定会话：消息不存在**或不属于该会话**都返回 null（外部不可区分）。
     * 正文为空时返回空串。
     */
    @Query(ToolResultPagingSql.CONTENT_RANGE)
    suspend fun contentRange(id: Long, sessionId: Long, startCp: Int, cpCount: Int): String?

    @Insert
    suspend fun insert(message: MessageEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(messages: List<MessageEntity>)

    @Update
    suspend fun update(message: MessageEntity)

    @Query("DELETE FROM messages WHERE sessionId = :sessionId AND id > :id")
    suspend fun deleteAfter(sessionId: Long, id: Long)

    @Query("DELETE FROM messages WHERE sessionId = :sessionId AND id >= :id")
    suspend fun deleteFrom(sessionId: Long, id: Long)

    /**
     * 按会话批量删消息（1.23.108，子代理会话清理用）。
     *
     * 为什么要显式删：`messages` 表对 `sessions` 声明了 `ON DELETE CASCADE`，
     * 但 **Room 默认不开启外键强制**（PRAGMA foreign_keys 默认 OFF），所以
     * `DELETE FROM sessions` 并不会真的把消息带走——不显式删就是一堆孤儿行。
     */
    @Query("DELETE FROM messages WHERE sessionId IN (:sessionIds)")
    suspend fun deleteBySessionIds(sessionIds: List<Long>): Int

    /** 模糊搜索消息正文；pattern 需预先用 [likeContainsPattern] 转义。 */
    @Query("SELECT * FROM messages WHERE content LIKE :pattern ESCAPE '\\' ORDER BY createdAt DESC LIMIT :limit")
    suspend fun search(pattern: String, limit: Int): List<MessageEntity>

    /**
     * 会话内模糊搜索的有界预览版（1.23.33 融合修订版）：
     * 只回传命中位置附近的固定窗口，不把完整正文读进内存。
     */
    @Query(ToolResultPagingSql.SESSION_SEARCH_PREVIEW)
    suspend fun searchSessionPreviews(
        sessionId: Long,
        pattern: String,
        needle: String,
        backoff: Int,
        windowChars: Int,
        limit: Int
    ): List<MessageSearchHit>

    /**
     * 取「早于 [before] 仍在 streaming」的助手消息：进程重启后的僵尸消息。
     * 正常收尾（含取消）都会把 streaming 改写成 OK/ERROR，所以只要一条消息在
     * 进程启动前就已经是 streaming，写它的那次运行必然随进程一起没了。
     */
    @Query(
        "SELECT * FROM messages WHERE role = 'assistant' AND status = 'streaming' " +
            "AND createdAt < :before ORDER BY id ASC"
    )
    suspend fun findStaleStreaming(before: Long): List<MessageEntity>

    /** 仅查询非空附件 JSON 列，避免附件垃圾回收时把整张 messages 表正文读进内存。 */
    @Query("SELECT attachmentsJson FROM messages WHERE attachmentsJson IS NOT NULL")
    suspend fun allAttachmentsJson(): List<String>
}

/**
 * 工具调用记录 + 所属会话 id。
 *
 * `tool_calls` 表只挂 messageId，要按会话筛选就得回查 messages；放在 SQL 侧 JOIN
 * 一次拿全，界面层不必再为每条记录查一次消息表。
 */
data class ToolCallRecordRow(
    @Embedded val call: com.mobileagent.model.ToolCallEntity,
    val sessionId: Long
)
