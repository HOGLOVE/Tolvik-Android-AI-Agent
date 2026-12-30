package com.mobileagent.ui.chat

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.mobileagent.notify.NotificationIdSpace
import com.mobileagent.util.AppLog

/**
 * 主对话后台保活前台服务。
 *
 * 职责：
 * 1. 挂载与 [ChatProgressNotifier] 相同的通知 ID（[NotificationIdSpace.CHAT_ID]）调用 `startForeground`，
 *    避免退后台或息屏后被系统 App Freezer（墓碑冻结）挂起线程或切断后台网络，且不会产生双通知。
 * 2. 运行期间持有带安全超时上限（30 分钟，进度刷新时续期）的 `PARTIAL_WAKE_LOCK` 与 `WifiLock`，
 *    防止息屏后 CPU / Wi-Fi 进入深度省电导致 SSE 长连接与工具任务中断。
 * 3. 若遇 Android 12+ 后台启动前台服务限制，安全降级回原有普通通知路径，不崩溃。
 * 4. 竞态防护：通过 [keepAliveWanted] 与 [lockGuard] 防御「刚 start 即 stop 导致僵尸前台服务」
 *    以及「销毁后跨线程 renewLocks 重新持锁泄漏」两类并发问题。
 */
class ChatKeepAliveService : Service() {

    private val lockGuard = Any()
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var destroyed = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        promoteToForeground()
        if (keepAliveWanted) {
            acquireLocks()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        activeInstance = this
        // Android 8+ 契约：通过 startForegroundService 拉起后必须先调用 startForeground，
        // 即使任务已瞬间结束也要先挂载再立即退出，防止抛 ForegroundServiceDidNotStartInTimeException。
        promoteToForeground()
        if (!keepAliveWanted) {
            stopImmediately()
            return START_NOT_STICKY
        }
        renewLocks()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
        synchronized(lockGuard) {
            destroyed = true
            releaseLocksLocked()
        }
        super.onDestroy()
    }

    private fun promoteToForeground() {
        val notification = ChatProgressNotifier.buildBootstrapNotification(this)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceCompat.startForeground(
                    this,
                    NotificationIdSpace.CHAT_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(NotificationIdSpace.CHAT_ID, notification)
            }
        }.onFailure { e ->
            AppLog.error("chat", "前台保活服务挂载通知失败，降级为普通运行：${e.message ?: e::class.simpleName}")
        }
    }

    private fun acquireLocks() {
        synchronized(lockGuard) {
            if (destroyed || !keepAliveWanted) return
            acquireLocksLocked()
        }
    }

    private fun acquireLocksLocked() {
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (pm != null && wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                    setReferenceCounted(false)
                    acquire(WAKE_LOCK_TIMEOUT_MS)
                }
            }
        }.onFailure { e ->
            AppLog.error("chat", "获取 PARTIAL_WAKE_LOCK 失败：${e.message ?: e::class.simpleName}")
        }
        runCatching {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wm != null && wifiLock == null) {
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(mode, WIFI_LOCK_TAG).apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        }.onFailure { e ->
            AppLog.error("chat", "获取 WifiLock 失败：${e.message ?: e::class.simpleName}")
        }
    }

    private fun renewLocks() {
        synchronized(lockGuard) {
            if (destroyed || !keepAliveWanted) return
            runCatching {
                val lock = wakeLock
                if (lock != null) {
                    lock.acquire(WAKE_LOCK_TIMEOUT_MS)
                } else {
                    acquireLocksLocked()
                }
            }
        }
    }

    private fun releaseLocksLocked() {
        runCatching {
            wakeLock?.let { if (it.isHeld) it.release() }
        }
        wakeLock = null
        runCatching {
            wifiLock?.let { if (it.isHeld) it.release() }
        }
        wifiLock = null
    }

    private fun stopImmediately() {
        runCatching {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }
        synchronized(lockGuard) {
            releaseLocksLocked()
        }
        stopSelf()
    }

    companion object {
        private const val WAKE_LOCK_TAG = "Tolvik:ChatKeepAlive"
        private const val WIFI_LOCK_TAG = "Tolvik:ChatKeepAliveWifi"

        /** 单次持锁安全上限 30 分钟；任务活跃期间随进度刷新自动续期，防异常永久锁电。 */
        private const val WAKE_LOCK_TIMEOUT_MS = 30 * 60_000L

        @Volatile
        private var activeInstance: ChatKeepAliveService? = null

        @Volatile
        internal var keepAliveWanted: Boolean = false
            private set

        /** 纯状态迁移判定：供单测验证 start/stop 竞态下不会残留僵尸保活态。 */
        internal fun markStartWanted() {
            keepAliveWanted = true
        }

        internal fun markStopWanted() {
            keepAliveWanted = false
        }

        /** 启动（或续期）主对话前台保活服务；若受系统后台限制则安全降级。 */
        fun start(context: Context) {
            markStartWanted()
            val appCtx = context.applicationContext ?: context
            val running = activeInstance
            if (running != null) {
                running.renewLocks()
                return
            }
            val intent = Intent(appCtx, ChatKeepAliveService::class.java)
            runCatching {
                ContextCompat.startForegroundService(appCtx, intent)
            }.onFailure { e ->
                AppLog.error("chat", "拉起前台保活服务受限，降级为普通通知：${e.message ?: e::class.simpleName}")
            }
        }

        /** 任务进度活跃时续期 WakeLock，确保超长任务不会在 30 分钟后丢锁。 */
        fun renewWakeLock() {
            if (!keepAliveWanted) return
            activeInstance?.renewLocks()
        }

        /**
         * 停止保活服务并释放唤醒锁。
         *
         * 若服务实例当前存活，优先同步摘掉前台态，确保紧随其后发出的「已结束/已中断」
         * 非常驻摘要通知不会被异步 `STOP_FOREGROUND_REMOVE` 误删。
         */
        fun stop(context: Context) {
            markStopWanted()
            val appCtx = context.applicationContext ?: context
            activeInstance?.stopImmediately()
            runCatching {
                appCtx.stopService(Intent(appCtx, ChatKeepAliveService::class.java))
            }
        }
    }
}
