package com.mobileagent.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import com.mobileagent.model.TaskStateEntity
import kotlinx.coroutines.flow.Flow


@Dao
interface TaskStateDao {

    /** 当前仍在跑的任务（恢复注入、状态块渲染都取它）。 */
    @Query("SELECT * FROM task_states WHERE sessionId = :sessionId AND status = 'RUNNING' ORDER BY id DESC LIMIT 1")
    suspend fun activeBySession(sessionId: Long): TaskStateEntity?

    /**
     * UI 观察用：当前仍在跑的任务状态。步骤表要实时刷新，故走 Flow 而不是 suspend 一次性查询。
     * 谓词与 [activeBySession] 完全一致，避免「注入用的是一条、界面显示的是另一条」。
     */
    @Query("SELECT * FROM task_states WHERE sessionId = :sessionId AND status = 'RUNNING' ORDER BY id DESC LIMIT 1")
    fun observeActiveBySession(sessionId: Long): Flow<TaskStateEntity?>

    /** 最近一条任务（不管状态），供 taskTail 判断「这个会话是否还有可恢复任务」。 */
    @Query("SELECT * FROM task_states WHERE sessionId = :sessionId ORDER BY id DESC LIMIT 1")
    suspend fun latestBySession(sessionId: Long): TaskStateEntity?

    /**
     * 按主键读一行（1.24.7）：轮间刷新用——`AgentRunner` 在 run 开头只取一次快照，
     * 模型轮内用 `task(plan)` / `task(step)` / `task(regoal)` 写进库的进度要让下一轮看到。
     */
    @Query("SELECT * FROM task_states WHERE id = :id LIMIT 1")
    suspend fun byId(id: Long): TaskStateEntity?

    @Insert
    suspend fun insert(state: TaskStateEntity): Long

    @Update
    suspend fun update(state: TaskStateEntity)

    /**
     * 字段级定向写回（1.24.6）：只改 checkpointJson 与 updatedAt，不碰 planJson / notes / goal / status。
     *
     * 为什么不再用 [update] 整行覆盖：`AgentRunner` 持有的是 run 开头的快照，模型在轮内用
     * `task(plan)` / `task(step)` 写进库的进度会被旧快照整行打回原样——表现为「步骤表被重置成旧计划」。
     * 定向 UPDATE 只动这两列，与并行工具改同一行其它列互不覆盖。
     */
    @Query("UPDATE task_states SET checkpointJson = :checkpointJson, updatedAt = :now WHERE id = :id")
    suspend fun updateCheckpoint(id: Long, checkpointJson: String, now: Long)

    /**
     * 终结任务并写 checkpoint（1.24.6）：只改 status / checkpointJson / updatedAt。
     * 预算耗尽标 TASK_INTERRUPTED、防空转硬停标 TASK_FAILED 两处用，口径同 [updateCheckpoint]。
     */
    @Query("UPDATE task_states SET status = :status, checkpointJson = :checkpointJson, updatedAt = :now WHERE id = :id")
    suspend fun finishWithCheckpoint(id: Long, status: String, checkpointJson: String, now: Long)

    @Query("UPDATE task_states SET status = :status, updatedAt = :now WHERE sessionId = :sessionId AND status = 'RUNNING'")
    suspend fun finishAllRunning(sessionId: Long, status: String, now: Long)

    /** 删除/回退消息时联动中断关联的 RUNNING 任务，避免被删消息对应的旧任务成为幽灵状态。 */
    @Query(
        "UPDATE task_states SET status = :status, updatedAt = :now " +
            "WHERE sessionId = :sessionId AND status = 'RUNNING' " +
            "AND (seedMessageId IS NULL OR seedMessageId >= :fromMessageId)"
    )
    suspend fun interruptFromMessage(sessionId: Long, fromMessageId: Long, status: String, now: Long)

    @Query("DELETE FROM task_states WHERE sessionId = :sessionId")
    suspend fun deleteBySession(sessionId: Long)

    @Query("DELETE FROM task_states WHERE sessionId IN (:sessionIds)")
    suspend fun deleteBySessionIds(sessionIds: List<Long>)

    /**
     * 删助手连带删会话时用：task_states 没有外键，不会随会话级联删除（1.23.13）。
     * 必须在删会话**之前**执行，否则子查询已查不到这些会话。
     */
    @Query("DELETE FROM task_states WHERE sessionId IN (SELECT id FROM sessions WHERE personaId = :personaId)")
    suspend fun deleteByPersona(personaId: Long)

    /** 清存量孤儿行（会话早已删掉、任务状态还留着的残留）。返回清掉的行数。 */
    @Query("DELETE FROM task_states WHERE sessionId NOT IN (SELECT id FROM sessions)")
    suspend fun deleteOrphans(): Int

    @Query("DELETE FROM task_states")
    suspend fun clear()
}
