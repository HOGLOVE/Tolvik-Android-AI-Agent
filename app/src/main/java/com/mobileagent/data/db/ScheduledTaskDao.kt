package com.mobileagent.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import com.mobileagent.model.DeviceScriptEntity
import com.mobileagent.model.ScheduledRunEntity
import com.mobileagent.model.ScheduledTaskEntity
import androidx.room.OnConflictStrategy
import kotlinx.coroutines.flow.Flow


@Dao
interface ScheduledTaskDao {

    @Query("SELECT * FROM scheduled_tasks ORDER BY id ASC")
    fun observeAll(): Flow<List<ScheduledTaskEntity>>

    @Query("SELECT * FROM scheduled_tasks")
    suspend fun all(): List<ScheduledTaskEntity>

    @Query("DELETE FROM scheduled_tasks")
    suspend fun clear()

    @Query("SELECT * FROM scheduled_tasks WHERE id = :id")
    suspend fun findById(id: Long): ScheduledTaskEntity?

    @Insert
    suspend fun insert(task: ScheduledTaskEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(tasks: List<ScheduledTaskEntity>)

    @Update
    suspend fun update(task: ScheduledTaskEntity)

    @Query("DELETE FROM scheduled_tasks WHERE id = :id")
    suspend fun delete(id: Long)

    /**
     * 只回写运行结果（1.23.15）。原先 findById → copy → update 整行回写，
     * 会把读与写之间用户改的标题 / 时间 / 启用态一起覆盖回旧值。任务已被删则 0 行，不会复活。
     */
    @Query("UPDATE scheduled_tasks SET lastRunAt = :at, lastResult = :result WHERE id = :id")
    suspend fun markRun(id: Long, at: Long, result: String)
}

/** 定时任务执行历史（WP-3.3），与任务表同库、独立 DAO。 */
@Dao
interface ScheduledRunDao {

    @Query("SELECT * FROM scheduled_runs ORDER BY startedAt DESC, id DESC LIMIT :limit")
    fun observeRecent(limit: Int): Flow<List<ScheduledRunEntity>>

    @Query("SELECT * FROM scheduled_runs WHERE taskId = :taskId ORDER BY startedAt DESC, id DESC LIMIT :limit")
    suspend fun forTask(taskId: Long, limit: Int): List<ScheduledRunEntity>

    @Query("SELECT * FROM scheduled_runs")
    suspend fun all(): List<ScheduledRunEntity>

    @Query("DELETE FROM scheduled_runs")
    suspend fun clear()

    @Insert
    suspend fun insert(run: ScheduledRunEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(runs: List<ScheduledRunEntity>)

    /** 删除单个任务的历史（用户显式清空某任务时调用）。 */
    @Query("DELETE FROM scheduled_runs WHERE taskId = :taskId")
    suspend fun deleteByTask(taskId: Long)

    /** 清理早于 [before] 的历史（保留策略：按时间）。 */
    @Query("DELETE FROM scheduled_runs WHERE startedAt < :before")
    suspend fun deleteOlderThan(before: Long)

    /**
     * 保留策略：按条数截断，只留最新的 [keep] 条。
     * 用 startedAt/id 降序定位分界线，注意同一毫秒内多条时按 id 一起比较。
     */
    @Query("DELETE FROM scheduled_runs WHERE id NOT IN (SELECT id FROM scheduled_runs ORDER BY startedAt DESC, id DESC LIMIT :keep)")
    suspend fun keepNewest(keep: Int)

    /** 历史总数（单测与保留策略验证用）。 */
    @Query("SELECT COUNT(*) FROM scheduled_runs")
    suspend fun count(): Int
}

@Dao
interface DeviceScriptDao {

    @Query("SELECT * FROM device_scripts ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<DeviceScriptEntity>>

    @Query("SELECT * FROM device_scripts ORDER BY createdAt DESC")
    suspend fun all(): List<DeviceScriptEntity>

    @Query("SELECT * FROM device_scripts WHERE name = :name LIMIT 1")
    suspend fun findByName(name: String): DeviceScriptEntity?

    @Insert
    suspend fun insert(script: DeviceScriptEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(scripts: List<DeviceScriptEntity>)

    @Query("UPDATE device_scripts SET name = :name WHERE id = :id")
    suspend fun rename(id: Long, name: String)

    @Query("DELETE FROM device_scripts WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("DELETE FROM device_scripts")
    suspend fun clear()
}
