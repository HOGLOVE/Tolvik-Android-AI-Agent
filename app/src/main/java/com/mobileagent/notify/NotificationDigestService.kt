package com.mobileagent.notify

import android.app.Notification
import android.content.pm.PackageManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.mobileagent.agent.tools.NotificationEntry
import com.mobileagent.agent.tools.SystemToolsSupport

/**
 * 通知收集服务：把最近收到的通知放进**进程内环形缓冲**，供 notifications_recent 工具读取。
 *
 * 刻意不落盘（不写 Room / 不写文件 / 不写日志正文）：通知正文常含验证码、私信、转账信息，
 * 持久化等于把隐私留在磁盘上。进程被杀后缓冲随之清空，工具会提示重新读取。
 *
 * 需要在系统里授予「通知使用权」（BIND_NOTIFICATION_LISTENER_SERVICE）才会被绑定；
 * 未授权时 [isConnected] 恒为 false，工具据此返回引导文案，而不是给出「没有通知」的假答案。
 */
class NotificationDigestService : NotificationListenerService() {

    override fun onListenerConnected() {
        connected = true
    }

    override fun onListenerDisconnected() {
        connected = false
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val notification = sbn?.notification ?: return
        val extras = notification.extras ?: return
        val packageName = sbn.packageName ?: return
        // 敏感应用守卫：银行、支付、密码管理器与验证器通知不进入 AI 可读环形缓冲
        if (com.mobileagent.device.SensitiveApps.isSensitive(packageName)) return

        // 标题/正文都取 extras：EXTRA_TEXT 是单行摘要，长文通知再退到 EXTRA_BIG_TEXT
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.takeIf { it.isNotBlank() }
            ?: extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
            ?: ""

        val entry = NotificationEntry(
            packageName = packageName,
            appLabel = appLabelOf(packageName),
            title = SystemToolsSupport.truncateNotificationText(title),
            text = SystemToolsSupport.truncateNotificationText(text),
            timestampMs = sbn.postTime.takeIf { it > 0L } ?: System.currentTimeMillis()
        )
        // 标题正文都空的（纯进度条、常驻服务通知）没有信息量，直接丢
        if (entry.title.isEmpty() && entry.text.isEmpty()) return
        record(entry)
    }

    private fun appLabelOf(packageName: String): String {
        appLabelCache[packageName]?.let { return it }
        val resolved = try {
            val info = packageManager.getApplicationInfo(packageName, 0)
            packageManager.getApplicationLabel(info).toString()
        } catch (e: PackageManager.NameNotFoundException) {
            packageName
        } catch (e: Exception) {
            packageName
        }
        if (appLabelCache.size >= MAX_LABEL_CACHE) appLabelCache.clear()
        appLabelCache[packageName] = resolved
        return resolved
    }

    companion object {
        /** 环形缓冲上限，与 notifications_recent 的 limit 上限一致。 */
        private const val CAPACITY = SystemToolsSupport.MAX_NOTIFICATION_LIMIT
        private const val MAX_LABEL_CACHE = 256
        private val appLabelCache = java.util.concurrent.ConcurrentHashMap<String, String>()

        private val lock = Any()

        /** 新通知从头进，超出容量从尾丢，因此顺序天然是「新 → 旧」。 */
        private val buffer: java.util.ArrayDeque<NotificationEntry> =
            java.util.ArrayDeque(CAPACITY)

        @Volatile
        private var connected: Boolean = false

        /** 系统是否已绑定本服务（= 用户是否给了通知使用权）。 */
        fun isConnected(): Boolean = connected

        /** 读最近 [limit] 条（新 → 旧）；无数据返回空表。 */
        fun recent(limit: Int): List<NotificationEntry> {
            val safe = if (limit <= 0) SystemToolsSupport.DEFAULT_NOTIFICATION_LIMIT
            else limit.coerceAtMost(CAPACITY)
            synchronized(lock) {
                if (buffer.isEmpty()) return emptyList()
                return buffer.take(safe)
            }
        }

        /** 写入一条通知（超容量时丢最旧的一条）。 */
        fun record(entry: NotificationEntry) {
            synchronized(lock) {
                if (buffer.size >= CAPACITY) buffer.pollLast()
                buffer.addFirst(entry)
            }
        }

        /** 清空缓冲（调试/隐私清理用）。 */
        fun clear() {
            synchronized(lock) { buffer.clear() }
        }
    }
}
