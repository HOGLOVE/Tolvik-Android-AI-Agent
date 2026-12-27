package com.mobileagent.data.repo

import com.mobileagent.data.db.ScheduledRunDao
import com.mobileagent.data.db.ScheduledTaskDao
import com.mobileagent.data.schedule.TaskScheduler
import com.mobileagent.model.ScheduledRunEntity
import com.mobileagent.model.ScheduledTaskEntity
import com.mobileagent.model.SCHEDULED_RUN_MAX_ROWS
import com.mobileagent.model.scheduledRunRetentionStart
import kotlinx.coroutines.flow.Flow

class ScheduledTaskRepository(
    private val dao: ScheduledTaskDao,
    private val scheduler: TaskScheduler,
    private val runDao: ScheduledRunDao? = null,
    private val transactionRunner: TransactionRunner = TransactionRunner.Direct
) {

    fun observeAll(): Flow<List<ScheduledTaskEntity>> = dao.observeAll()

    suspend fun get(id: Long): ScheduledTaskEntity? = dao.findById(id)

    suspend fun add(task: ScheduledTaskEntity): Long {
        val id = dao.insert(task)
        scheduler.enqueue(task.copy(id = id))
        return id
    }

    suspend fun update(task: ScheduledTaskEntity) {
        val previous = transactionRunner.run {
            val prev = dao.findById(task.id)
            val merged = if (prev != null) {
                task.copy(lastRunAt = prev.lastRunAt, lastResult = prev.lastResult)
            } else {
                task
            }
            dao.update(merged)
            prev
        }
        val scheduleChanged = previous == null ||
            previous.enabled != task.enabled ||
            previous.scheduleType != task.scheduleType ||
            previous.intervalMinutes != task.intervalMinutes ||
            previous.weekday != task.weekday ||
            previous.hour != task.hour ||
            previous.minute != task.minute
        if (scheduleChanged) {
            scheduler.enqueue(task)
        }
    }

    suspend fun delete(id: Long) {
        scheduler.cancel(id)
        dao.delete(id)
    }

    fun runNow(id: Long) = scheduler.runNow(id)

    /**
     * 回写任务最近一次结果，并追加一条执行历史（WP-3.3）。
     *
     * 历史写入失败不能影响任务结果回写：用 runCatching 包住，任务本身照常结束。
     * 保留策略按「时间窗 + 条数上限」双保险清理，超期或超量的旧行删除。
     */
    suspend fun markRun(id: Long, at: Long, result: String, ok: Boolean = true, attempt: Int = 0) {
        dao.markRun(id, at, result)
        val runs = runDao ?: return
        val task = dao.findById(id) ?: return
        com.mobileagent.util.runCatchingCancellable {
            transactionRunner.run {
                runs.insert(
                    ScheduledRunEntity(
                        taskId = id,
                        taskTitle = task.title,
                        type = task.type,
                        startedAt = at,
                        finishedAt = System.currentTimeMillis(),
                        ok = ok,
                        result = result,
                        attempt = attempt
                    )
                )
                runs.deleteOlderThan(scheduledRunRetentionStart(at))
                runs.keepNewest(SCHEDULED_RUN_MAX_ROWS)
            }
        }
    }

    /** 执行历史（最近 [limit] 条，按时间倒序）。无 runDao 时返回空流由调用方处理。 */
    fun observeRuns(limit: Int = 100): Flow<List<ScheduledRunEntity>>? = runDao?.observeRecent(limit)

    suspend fun runsForTask(taskId: Long, limit: Int = 50): List<ScheduledRunEntity> =
        runDao?.forTask(taskId, limit).orEmpty()

    /** 清空某任务的历史（与任务删除解耦，供用户显式操作）。 */
    suspend fun clearRunsForTask(taskId: Long) = runDao?.deleteByTask(taskId)

    /** 启动时按库里的启用状态重新登记（幂等）。 */
    suspend fun rescheduleAll() {
        dao.all().forEach { if (it.enabled) scheduler.ensureRegistered(it) }
    }
}
