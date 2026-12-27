package com.mobileagent.ui.chat

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 运行中通知卡片里的「停止」按钮接收器。
 *
 * 注册在 Manifest 且 `exported=false`，action 带包名前缀，外部应用发不过来。
 * 卡片内 ImageView 的 PendingIntent 与降级路径里 addAction 的 PendingIntent 都指向这里，
 * 所以三层降级链上「停止入口」始终存在。
 */
class ChatRunActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_STOP_RUN) return
        val sessionId = intent.getLongExtra(EXTRA_SESSION_ID, -1L)
        if (sessionId <= 0L) return
        // 没有 ViewModel 接手（例如进程刚重启、运行已结束）时，至少把僵尸通知撤掉
        if (!RunBridge.requestStop(sessionId)) {
            ChatProgressNotifier.cancel(context)
        }
    }

    companion object {
        const val ACTION_STOP_RUN = "com.mobileagent.action.CHAT_RUN_STOP"
        const val EXTRA_SESSION_ID = "session_id"
    }
}
