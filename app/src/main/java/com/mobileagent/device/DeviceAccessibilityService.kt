package com.mobileagent.device

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.Build
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 无障碍服务：让 AI 能读屏并操作界面。需用户在系统设置里手动开启。
 *
 * 敏感应用守卫：银行 / 密码管理器 / 验证器界面一律不读屏、不截图、不点击，
 * 命中判断见 [SensitiveApps]；具体拦截点在 [AccessibilityDeviceController]。
 */
class DeviceAccessibilityService : AccessibilityService() {

    /**
     * 最近一次「窗口切换」事件里的包名，仅作 [currentPackageName] 的兜底：
     * 有些界面（如刚切过去、根节点还没就绪）拿不到 rootInActiveWindow。
     */
    @Volatile
    private var lastWindowPackage: String? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _connected.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 只跟窗口切换：内容变化事件可能来自后台窗口，容易把前台包名记错
        if (event == null || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg.isNotBlank()) lastWindowPackage = pkg
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        _connected.value = false
        return super.onUnbind(intent)
    }

    /**
     * 当前前台包名：优先用活动窗口根节点的包名（与读屏同一来源，不引入新依赖），
     * 取不到再退回窗口切换事件缓存；都没有则返回 null。
     */
    fun currentPackageName(): String? {
        val root = runCatching { rootInActiveWindow }.getOrNull()
        val fromRoot = try {
            root?.packageName?.toString()
        } finally {
            if (root != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                @Suppress("DEPRECATION")
                runCatching { root.recycle() }
            }
        }
        if (!fromRoot.isNullOrBlank()) return fromRoot
        return lastWindowPackage
    }

    /** 当前前台是否敏感应用（银行/密码管理器）。命中即禁止读屏、截图与点击类操作。 */
    fun isForegroundSensitive(): Boolean = SensitiveApps.isSensitive(currentPackageName())

    companion object {
        @Volatile
        var instance: DeviceAccessibilityService? = null
            private set

        private val _connected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _connected.asStateFlow()
    }
}
