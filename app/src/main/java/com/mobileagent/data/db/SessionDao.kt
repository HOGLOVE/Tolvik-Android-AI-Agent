package com.mobileagent.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import com.mobileagent.model.SESSION_KIND_SUBAGENT
import com.mobileagent.model.SESSION_KIND_USER
import com.mobileagent.model.SessionEntity
import androidx.room.OnConflictStrategy
import kotlinx.coroutines.flow.Flow


@Dao
interface SessionDao {

    @Query("SELECT * FROM sessions ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<SessionEntity>>

    /**
     * 抽屉用：只观察绑定到某个助手的会话。-1 是「默认助手」桶（无实体行），也走这条查询。
     * 排序沿用 updatedAt DESC，与 [observeAll] 一致。
     *
     * 1.23.108（DB v37）：过滤掉 `kind = 'subagent'` 的子代理运行会话。子代理从内存
     * store 改成落库后，它的会话会真实写进 sessions 表——不过滤的话用户抽屉里会
     * 混进一堆「子代理会话」。**注意 [observeAll] 刻意不过滤**：那条给导出/备份用，
     * 必须全量，否则备份会漏掉子代理会话。
     */
    @Query(
        "SELECT * FROM sessions WHERE personaId = :personaId AND kind = '$SESSION_KIND_USER' " +
            "ORDER BY updatedAt DESC"
    )
    fun observeByPersona(personaId: Long): Flow<List<SessionEntity>>

    /** 启动回填用：把仍挂在某个 personaId 上的会话整体改挂到另一个助手，返回改动行数。 */
    @Query("UPDATE sessions SET personaId = :toPersonaId WHERE personaId = :fromPersonaId")
    suspend fun assignPersonaToSessions(fromPersonaId: Long, toPersonaId: Long): Int

    @Query("SELECT COUNT(*) FROM sessions WHERE personaId = :personaId")
    suspend fun countByPersona(personaId: Long): Int

    @Query("SELECT * FROM sessions ORDER BY id ASC")
    suspend fun all(): List<SessionEntity>

    @Query("DELETE FROM sessions")
    suspend fun clear()

    @Query("SELECT * FROM sessions WHERE id = :id")
    suspend fun findById(id: Long): SessionEntity?

    @Insert
    suspend fun insert(session: SessionEntity): Long

    /** 批量写入（恢复备份用）：逐条 insert 在万级行时会把恢复拖到几十秒。 */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(sessions: List<SessionEntity>)

    /**
     * 人工改名（DB v35 起同步写 titleState/titleSource = 'user'）。
     *
     * 这是「用户明确表达意图」的唯一入口：写完之后 commitAutoTitle 的
     * `WHERE titleSource != 'user'` 会永远拒写，自动命名再也不可能盖掉人工标题。
     */
    @Query(
        "UPDATE sessions SET title = :title, titleState = 'user', titleSource = 'user', " +
            "updatedAt = :now WHERE id = :id"
    )
    suspend fun rename(id: Long, title: String, now: Long)

    /** 仅当标题仍是派发时看到的占位标题才自动改名，避免覆盖用户手动重命名。 */
    @Query("UPDATE sessions SET title = :newTitle, updatedAt = :now WHERE id = :id AND title = :expectedTitle")
    suspend fun renameIfTitleMatches(id: Long, expectedTitle: String, newTitle: String, now: Long): Int

    /**
     * 抢占一次自动命名机会（DB v35）：CAS 语义，返回 1 才算抢到。
     *
     * 条件里同时带状态与次数，是为了让「并发的两轮对话」或「同轮重复回调」只有一方成功：
     * 抢到后 titleAttempts +1，后到的请求次数对不上就直接返回 0，不会重复调用模型。
     * 注意 SQL 里的 titleAttempts 必须在赋值右侧读旧值——SQLite 的 UPDATE 语义保证
     * 右侧表达式都基于旧行，所以 `titleAttempts = titleAttempts + 1` 就是自增。
     */
    @Query(
        "UPDATE sessions SET titleAttempts = titleAttempts + 1 " +
            "WHERE id = :id AND titleState = :state AND titleAttempts = :attempts"
    )
    suspend fun claimTitleAttempt(id: Long, state: String, attempts: Int): Int

    /**
     * 提交自动标题（DB v35）：置 titleState='done' + 记录来源。
     *
     * `titleSource != 'user'` 是最后一道闸：即便抢占时状态是 pending，
     * 中途用户手动改过名（source 变 user），这次自动写入也会被拒掉（返回 0）。
     *
     * [allowUserOverride] 是给「用户显式确认覆盖」开的唯一一个口子：只有
     * ChatViewModel.regenerateSessionTitle 在确认弹窗里点了覆盖（overwriteUserTitle=true）
     * 才会传 true。自动命名链路（首轮成功后自动起标题、以及它的 http 失败兜底 fallback）
     * 永远用默认值 false，因此「人工标题不被自动覆盖」的语义完全不变。
     */
    @Query(
        "UPDATE sessions SET title = :title, titleState = 'done', titleSource = :source, " +
            "updatedAt = :now WHERE id = :id AND (titleSource != 'user' OR :allowUserOverride = 1)"
    )
    suspend fun commitAutoTitle(
        id: Long,
        title: String,
        source: String,
        now: Long,
        allowUserOverride: Boolean = false
    ): Int

    /**
     * 标记自动命名失败（DB v35）：pending → failed，终态。
     *
     * 写 failed 而不是退回 pending，是为了避免「模型每次都失败」的会话在每轮对话
     * 都白烧一次命名请求；用户下次手动改名仍然有效（那条路径不看状态）。
     */
    @Query("UPDATE sessions SET titleState = 'failed' WHERE id = :id AND titleState = 'pending'")
    suspend fun markTitleFailed(id: Long)

    /**
     * 重置自动命名状态（1.23.82）：用户点「重新生成标题」时把 pending + attempts=0 写回去，
     * 让 [claimTitleAttempt] 的 CAS 条件重新成立，本次生成不受历史次数限制。
     *
     * `titleSource != 'user'` 与 [commitAutoTitle] 是同一条闸：人工命名过的会话默认
     * 不会被重置（返回 0，调用方打日志跳过）。
     *
     * [allowUserOverride] 同样只由「用户在二次确认弹窗里点了覆盖」这一条路径传 true
     * （见 ChatViewModel.regenerateSessionTitle 的 overwriteUserTitle）。它只放开「能不能重置」，
     * 不改变其它语义：自动命名链路永远用默认 false，人工标题照样受保护。
     * 刻意不改 titleSource：重置期间旧标题还在，来源要等 commit 时才知道。
     */
    @Query(
        "UPDATE sessions SET titleState = 'pending', titleAttempts = 0 " +
            "WHERE id = :id AND (titleSource != 'user' OR :allowUserOverride = 1)"
    )
    suspend fun resetTitleForRegeneration(id: Long, allowUserOverride: Boolean = false): Int

    @Query("UPDATE sessions SET contextSummary = :summary, summaryUpToId = :upToId WHERE id = :id")
    suspend fun updateSummary(id: Long, summary: String?, upToId: Long?)

    /**
     * 记忆未提炼区间游标（1.21.19）：只把 id 大于它的消息交给抽取，
     * 避免同一段对话在多次复盘时被反复提炼成重复记忆。
     */
    @Query("UPDATE sessions SET memoryCursorId = :cursorId WHERE id = :id")
    suspend fun updateMemoryCursor(id: Long, cursorId: Long)

    /**
     * 写入会话级运行配置覆盖（1.23.42）。
     *
     * 四个参数一起写，null 表示清除该项覆盖、回到继承全局。
     * 不做「只更新非空字段」的魔法：调用方要保留其它维度时，先从当前行取值再传入，
     * 避免两次更新之间被并发改动覆盖。
     */
    @Query(
        "UPDATE sessions SET providerOverride = :providerId, modelOverride = :model, " +
            "thinkingOverride = :thinking, perfOverride = :perf, " +
            "imageModelOverride = :imageModel, videoModelOverride = :videoModel WHERE id = :id"
    )
    suspend fun updateRunOverrides(
        id: Long,
        providerId: String?,
        model: String?,
        thinking: String?,
        perf: String?,
        imageModel: String?,
        videoModel: String?
    )

    @Query("UPDATE sessions SET updatedAt = :now WHERE id = :id")
    suspend fun touch(id: Long, now: Long)

    @Query("DELETE FROM sessions WHERE id = :id")
    suspend fun delete(id: Long)

    /**
     * 删除挂在某个助手名下的全部会话，返回删除行数。
     * 注意：Room 默认不开启 PRAGMA foreign_keys，外键级联不会自动生效；
     * 调用方必须先按 500 分块清理 tool_calls / messages / task_states 再删会话行。
     */
    @Query("DELETE FROM sessions WHERE personaId = :personaId")
    suspend fun deleteByPersona(personaId: Long): Int

    /**
     * 清理某类会话里最旧的若干条（1.23.108，子代理会话防膨胀）。
     *
     * 子代理会话落库后每次 spawn 都会新增一条，长期使用会无限增长。
     * 保留最近 [keep] 条、删掉更早的，是**保底**而非归档——子代理会话的用途
     * 就是「跑完能回看几步」和「近期可 resume」，陈年记录没有保留价值。
     *
     * 只删 `kind` 匹配的行，绝不碰用户主会话。注意消息**不会**被自动带走：
     * `messages` 虽有 `ON DELETE CASCADE`，但 Room 默认不开启外键强制，
     * 所以调用方要先取 [idsOfKind] 再显式删消息（见 [SubAgentSessionPruner]）。
     */
    @Query("DELETE FROM sessions WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<Long>): Int

    /** 某类会话的全部 id，按从旧到新（子代理清理用）。 */
    @Query("SELECT id FROM sessions WHERE kind = :kind ORDER BY id ASC")
    suspend fun idsOfKind(kind: String): List<Long>

    /** 某类会话的总条数（清理策略判断是否需要动手用）。 */
    @Query("SELECT COUNT(*) FROM sessions WHERE kind = :kind")
    suspend fun countOfKind(kind: String): Int

    // ---- 子代理归属（1.23.108，DB v38）----

    /**
     * 某父会话名下的全部子代理会话 id。
     *
     * 删父会话时据此连带清理（见 [com.mobileagent.data.repo.ChatRepository.deleteSession]）。
     * 不按 `kind` 过滤：能挂 `parentSessionId` 的本来就只可能是子代理会话，
     * 多加一个条件反而会在将来引入别的子会话类型时漏删。
     */
    @Query("SELECT id FROM sessions WHERE parentSessionId = :parentId ORDER BY id ASC")
    suspend fun idsByParent(parentId: Long): List<Long>

    /** 全部子代理会话 id，从旧到新（「清理所有子代理会话」手动入口用）。 */
    @Query("SELECT id FROM sessions WHERE kind = '$SESSION_KIND_SUBAGENT' ORDER BY id ASC")
    suspend fun allSubAgentIds(): List<Long>

    /** 某个父会话名下还有多少条子代理会话（删父会话前的确认提示用）。 */
    @Query("SELECT COUNT(*) FROM sessions WHERE parentSessionId = :parentId")
    suspend fun countByParent(parentId: Long): Int

    /** 最近更新的用户主会话（下推过滤、排序与条数上限到 SQLite，避免全表扫子代理会话）。 */
    @Query("SELECT * FROM sessions WHERE kind = '$SESSION_KIND_USER' ORDER BY updatedAt DESC LIMIT :limit")
    suspend fun recentUserSessions(limit: Int): List<SessionEntity>
}
