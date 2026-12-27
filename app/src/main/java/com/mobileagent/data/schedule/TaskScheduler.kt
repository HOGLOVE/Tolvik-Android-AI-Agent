package com.mobileagent.data.schedule

import android.content.Context
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.mobileagent.model.SCHEDULE_INTERVAL
import com.mobileagent.model.SCHEDULE_WEEKLY
import com.mobileagent.model.ScheduledTaskEntity
import java.util.Calendar
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/** 用 WorkManager 排/取消定时任务；每个任务一个唯一周期任务。 */
class TaskScheduler(private val context: Context) {

    fun enqueue(task: ScheduledTaskEntity) {
        if (!task.enabled) {
            cancel(task.id)
            return
        }
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            workName(task.id),
            // 用 CANCEL_AND_REENQUEUE：UPDATE 会保留原入队时间，改「每天 8:00→20:00」不重算 initialDelay，
            // 得等下一个周期才生效
            ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE,
            build(task)
        )
    }

    /** 启动登记用：已存在同名单任务时不取消不重置周期，避免冷启动让 INTERVAL 立即执行。 */
    fun ensureRegistered(task: ScheduledTaskEntity) {
        if (!task.enabled) {
            cancel(task.id)
            return
        }
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            workName(task.id),
            ExistingPeriodicWorkPolicy.KEEP,
            build(task)
        )
    }

    fun cancel(id: Long) {
        WorkManager.getInstance(context).cancelUniqueWork(workName(id))
        ScheduledTaskWorker.removeMutex(id)
    }

    fun runNow(id: Long) {
        val request = OneTimeWorkRequestBuilder<ScheduledTaskWorker>()
            .setInputData(workDataOf(KEY_TASK_ID to id))
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            "scheduled-task-now-$id",
            ExistingWorkPolicy.KEEP,
            request
        )
    }

    private fun build(task: ScheduledTaskEntity) = when (task.scheduleType) {
        SCHEDULE_INTERVAL -> PeriodicWorkRequestBuilder<ScheduledTaskWorker>(
            task.intervalMinutes.coerceAtLeast(MIN_INTERVAL_MINUTES).toLong(),
            TimeUnit.MINUTES
        ).setInputData(workDataOf(KEY_TASK_ID to task.id)).build()

        SCHEDULE_WEEKLY -> PeriodicWorkRequestBuilder<ScheduledTaskWorker>(7, TimeUnit.DAYS)
            .setInitialDelay(
                delayToNextWeekday(
                    task.weekday,
                    task.hour,
                    task.minute,
                    System.currentTimeMillis()
                ),
                TimeUnit.MILLISECONDS
            )
            .setInputData(workDataOf(KEY_TASK_ID to task.id))
            .build()

        else -> PeriodicWorkRequestBuilder<ScheduledTaskWorker>(24, TimeUnit.HOURS)
            .setInitialDelay(
                delayToNextDaily(task.hour, task.minute, System.currentTimeMillis()),
                TimeUnit.MILLISECONDS
            )
            .setInputData(workDataOf(KEY_TASK_ID to task.id))
            .build()
    }

    companion object {
        const val KEY_TASK_ID = "taskId"
        const val MIN_INTERVAL_MINUTES = 15

        private fun workName(id: Long) = "scheduled-task-$id"

        /**
         * 距离「下一个 hh:mm」还有多少毫秒（每日任务用，纯函数，便于单测）。
         *
         * [zone] 必须与 [delayToNextWeekday] 一致地显式传入：`Calendar.getInstance()` 取的是
         * JVM 默认时区，而 App 从不调用 `TimeZone.setDefault(...)`。设备/容器默认时区与用户
         * 设定不一致时，用户填的 08:00 会被当成默认时区的 08:00 排期，首次触发时间偏。
         */
        fun delayToNextDaily(
            hour: Int,
            minute: Int,
            nowMillis: Long,
            zone: TimeZone = TimeZone.getDefault()
        ): Long {
            val now = Calendar.getInstance(zone).apply { timeInMillis = nowMillis }
            val next = (now.clone() as Calendar).apply {
                set(Calendar.HOUR_OF_DAY, hour.coerceIn(0, 23))
                set(Calendar.MINUTE, minute.coerceIn(0, 59))
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
                if (!after(now)) add(Calendar.DAY_OF_YEAR, 1)
            }
            return (next.timeInMillis - now.timeInMillis).coerceAtLeast(0)
        }

        /**
         * 距离「下一个指定星期几的 hh:mm」还有多少毫秒（纯函数，便于单测）。
         * weekday：1=周一 … 7=周日。
         */
        fun delayToNextWeekday(
            weekday: Int,
            hour: Int,
            minute: Int,
            nowMillis: Long,
            zone: TimeZone = TimeZone.getDefault()
        ): Long {
            val now = Calendar.getInstance(zone).apply { timeInMillis = nowMillis }
            val target = (now.clone() as Calendar).apply {
                set(Calendar.HOUR_OF_DAY, hour.coerceIn(0, 23))
                set(Calendar.MINUTE, minute.coerceIn(0, 59))
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
                // Calendar.DAY_OF_WEEK：1=周日 … 7=周六；weekday：1=周一 … 7=周日
                val targetDow = if (weekday in 1..7) weekday % 7 + 1 else Calendar.MONDAY
                var delta = targetDow - get(Calendar.DAY_OF_WEEK)
                if (delta < 0 || (delta == 0 && !after(now))) delta += 7
                add(Calendar.DAY_OF_YEAR, delta)
            }
            return (target.timeInMillis - now.timeInMillis).coerceAtLeast(0)
        }
    }
}
