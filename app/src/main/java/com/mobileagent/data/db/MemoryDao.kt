package com.mobileagent.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import com.mobileagent.model.MemoryEntity
import androidx.room.OnConflictStrategy
import kotlinx.coroutines.flow.Flow


@Dao
interface MemoryDao {

    @Query("SELECT * FROM memories ORDER BY pinned DESC, updatedAt DESC")
    fun observeAll(): Flow<List<MemoryEntity>>

    @Query("SELECT * FROM memories")
    suspend fun all(): List<MemoryEntity>

    /**
     * 归一化去重计数（P2-13② 影子列）：直接比较 [MemoryEntity.normalized] 影子列。
     *
     * 旧实现（P2-11①）在 SQL 里叠 6 层 `replace` 删空白、Kotlin 侧另有一套
     * `isWhitespace() || NBSP`——两套集合永远不可能保证相等（P2-13 实测有 23 个码点
     * 只在 Kotlin 侧被删，如 U+2003 EM SPACE 仍可绕过去重）。现在归一化**只有
     * [com.mobileagent.data.repo.normalizeMemory] 一个实现**，写入时算好落进影子列，
     * SQL 只做等值比较，双实现的口径漂移从根上消失。
     *
     * 传入的 :key 必须是 normalizeMemory 的输出。
     */
    @Query("SELECT COUNT(*) FROM memories WHERE normalized = :key")
    suspend fun countByNormalizedContent(key: String): Int

    @Query("""
        SELECT COUNT(*) FROM memories
        WHERE normalized = :key
          AND enabled = 1
          AND supersededBy IS NULL
          AND ((:personaId IS NULL AND personaId IS NULL) OR personaId = :personaId)
    """)
    suspend fun countActiveByNormalizedContent(key: String, personaId: Long?): Int

    @Query("DELETE FROM memories")
    suspend fun clear()

    @Query("SELECT * FROM memories WHERE enabled = 1 ORDER BY pinned DESC, updatedAt DESC")
    suspend fun enabled(): List<MemoryEntity>

    @Insert
    suspend fun insert(memory: MemoryEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(memories: List<MemoryEntity>)

    @Update
    suspend fun update(memory: MemoryEntity)

    /** 仅在正文未变化时回填向量，避免网络请求期间的旧快照覆盖用户刚编辑的记忆。 */
    @Query("""
        UPDATE memories
        SET embedding = :embedding, embeddingDim = :embeddingDim, embeddingModel = :embeddingModel
        WHERE id = :id
          AND content = :content
          AND enabled = 1
          AND supersededBy IS NULL
          AND (expiresAt IS NULL OR expiresAt <= 0 OR expiresAt > :now)
    """)
    suspend fun updateEmbeddingIfContentMatches(
        id: Long,
        content: String,
        embedding: String,
        embeddingDim: Int,
        embeddingModel: String,
        now: Long
    ): Int

    /**
     * 自动记忆 MERGE 的比较并交换式局部更新：只在目标正文与更新时间仍匹配、且目标仍有效时写入。
     * 不整行 REPLACE，避免嵌入请求期间用户修改状态/归属后被旧快照覆盖。
     *
     * `expiresAt` 必须随 MERGE 一起刷新：合并意味着「这条结论被更新了、仍然有效」，若只刷
     * `updatedAt` 不刷 `expiresAt`，到期时间还停在旧值 —— 一条刚更新过的记忆反而会比
     * 不更新时更早被清掉。`project` 类是 MERGE 的主要来源（占有效记忆 67.5%），
     * 漏刷等于让 TTL 在主路径上失效。
     */
    @Query("""
        UPDATE memories
        SET content = :content,
            normalized = :normalized,
            updatedAt = :updatedAt,
            confidence = :confidence,
            embedding = :embedding,
            embeddingDim = :embeddingDim,
            embeddingModel = :embeddingModel,
            expiresAt = :expiresAt
        WHERE id = :id
          AND content = :expectedContent
          AND updatedAt = :expectedUpdatedAt
          AND enabled = 1
          AND supersededBy IS NULL
          AND (expiresAt IS NULL OR expiresAt <= 0 OR expiresAt > :now)
          AND ((:personaId IS NULL AND personaId IS NULL) OR personaId = :personaId)
    """)
    suspend fun mergeIfCurrent(
        id: Long,
        expectedContent: String,
        expectedUpdatedAt: Long,
        content: String,
        normalized: String,
        updatedAt: Long,
        confidence: Int,
        embedding: String,
        embeddingDim: Int,
        embeddingModel: String,
        expiresAt: Long?,
        now: Long,
        personaId: Long?
    ): Int

    /** 仅把仍是当前有效版本的目标标记为被取代；失败时新记忆保留为普通新增。 */
    @Query("""
        UPDATE memories
        SET supersededBy = :newId, updatedAt = :updatedAt
        WHERE id = :id
          AND content = :expectedContent
          AND updatedAt = :expectedUpdatedAt
          AND enabled = 1
          AND supersededBy IS NULL
          AND (expiresAt IS NULL OR expiresAt <= 0 OR expiresAt > :now)
          AND ((:personaId IS NULL AND personaId IS NULL) OR personaId = :personaId)
    """)
    suspend fun supersedeIfCurrent(
        id: Long,
        expectedContent: String,
        expectedUpdatedAt: Long,
        newId: Long,
        updatedAt: Long,
        now: Long,
        personaId: Long?
    ): Int

    @Query("SELECT * FROM memories WHERE id = :id LIMIT 1")
    suspend fun findById(id: Long): MemoryEntity?

    @Query("DELETE FROM memories WHERE id = :id")
    suspend fun delete(id: Long)

    /** 命中回写：被检索注入过的记忆累加使用次数与最后使用时间（1.21.18）。 */
    @Query("UPDATE memories SET useCount = useCount + 1, lastUsedAt = :now WHERE id IN (:ids)")
    suspend fun bumpUsage(ids: List<Long>, now: Long)

    /** 一键提升为全局：把指定记忆的归属助手清空，所有助手共享（1.21.20）。 */
    @Query("UPDATE memories SET personaId = NULL, updatedAt = :now WHERE id IN (:ids)")
    suspend fun promoteToGlobal(ids: List<Long>, now: Long)

    /**
     * 按 id 批量设置过期时间（1.23.104 治理能力）。
     *
     * **刻意不更新 `updatedAt`**：过期是「治理动作」，不是「内容修改」。若顺手刷新 `updatedAt`，
     * 记忆页「待清理」判据（`useCount == 0 && now - updatedAt >= 30 天`）会立刻把刚标过期的
     * 条目当成「最近更新过」而移出待清理档——治理反而让条目消失在治理视图里。
     *
     * [expiresAt] 传 0 或负数表示取消过期（与召回侧 `expiresAt <= 0` 视为永不过期的口径一致）。
     */
    @Query("UPDATE memories SET expiresAt = :expiresAt WHERE id IN (:ids)")
    suspend fun setExpiresAt(ids: List<Long>, expiresAt: Long)
}
