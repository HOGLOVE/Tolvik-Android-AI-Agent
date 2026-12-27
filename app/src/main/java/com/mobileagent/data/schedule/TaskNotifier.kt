package com.mobileagent.data.schedule

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.mobileagent.MainActivity
import com.mobileagent.R
import com.mobileagent.model.ScheduledTaskEntity
import com.mobileagent.notify.NotificationIdSpace

/** 定时任务结果通知；未授予通知权限时静默跳过。 */
object TaskNotifier {

    const val CHANNEL_ID = "scheduled_tasks"

    /**
     * 通知 tag 与 requestCode 都取自 [NotificationIdSpace]：本类用自增的 `task.id` 当通知 id，
     * 与聊天进度通知写死的 `0x0C4A`(3146) 落在同一空间，而 channel 不同**不隔离**。
     *
     * tag 隔开通知、requestCode or 高位隔开 PendingIntent，**两处缺一不可**：
     * 只隔通知会留下「通知不撞了但点击仍跳错」的半个修复。
     */
    private const val TAG = NotificationIdSpace.TASK_TAG

    fun ensureChannel(context: Context) {        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = context.getString(R.string.notif_channel_desc)
            }
        )
    }

    /**
     * 前台服务通知（1.23.42）。
     *
     * WorkManager 对普通 Worker 的执行上限约 10 分钟，AI 任务（多轮 + 工具）很容易超时被杀。
     * 走 `setForeground` 后任务获得「用户可见的进行中」状态，不再受 10 分钟限制。
     * 这张通知**不检查** POST_NOTIFICATIONS：没有授权时系统只是不展示，服务本身仍可运行。
     */
    fun foregroundNotification(context: Context, task: ScheduledTaskEntity): android.app.Notification {
        ensureChannel(context)
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(context.getString(R.string.notif_title, task.title))
            .setContentText(context.getString(R.string.task_running_foreground))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    fun notify(context: Context, task: ScheduledTaskEntity, result: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        ensureChannel(context)

        val intent = Intent(context, MainActivity::class.java)
        val pending = PendingIntent.getActivity(
            context,
            NotificationIdSpace.taskRequestCode(task.id),
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(context.getString(R.string.notif_title, task.title))
            .setContentText(result)
            .setStyle(NotificationCompat.BigTextStyle().bigText(result))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .build()

        runCatching { NotificationManagerCompat.from(context).notify(TAG, task.id.toInt(), notification) }
    }
}
