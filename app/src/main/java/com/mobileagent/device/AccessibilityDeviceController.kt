package com.mobileagent.device

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import com.mobileagent.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.coroutines.resume

/** 基于无障碍服务的设备控制实现（P5a 的主通道）。 */
class AccessibilityDeviceController(
    private val screenshotDir: File
) : DeviceController {

    override val channel: DeviceChannel = DeviceChannel.ACCESSIBILITY

    private val service: DeviceAccessibilityService? get() = DeviceAccessibilityService.instance

    /**
     * 最近一次被敏感应用拦下的原因（中文），成功执行时清空。
     * 布尔型操作（点击/滑动/输入）本身只能返回 false，上层若要把原因回给模型，
     * 可读这里；读屏（[uiTree]）则直接把原因写进返回值。
     */
    @Volatile
    override var lastBlockedReason: String? = null
        private set

    override fun isReady(): Boolean = service != null

    override fun capabilities(): Set<DeviceCapability> = buildSet {
        add(DeviceCapability.UI_TREE)
        add(DeviceCapability.GESTURE)
        add(DeviceCapability.KEYS)
        add(DeviceCapability.LAUNCH_APP)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) add(DeviceCapability.SCREENSHOT)
        // 输入依赖当前有可编辑焦点控件
        add(DeviceCapability.TEXT_INPUT)
    }

    override suspend fun uiTree(maxNodes: Int): String = withContext(Dispatchers.Main) {
        val svc = service
            ?: return@withContext "（无法读取当前窗口：无障碍服务未连接或当前页面不可读）"
        // 敏感应用守卫：银行/密码管理器界面一律不出节点树（读屏前拦截，先取前台包名）
        if (svc.isForegroundSensitive()) {
            val reason = blockedMessage(svc)
            lastBlockedReason = reason
            return@withContext reason
        }
        lastBlockedReason = null
        val root = svc.rootInActiveWindow
            ?: return@withContext "（无法读取当前窗口：无障碍服务未连接或当前页面不可读）"
        val builder = StringBuilder()
        var count = 0
        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || count >= maxNodes || depth > MAX_UI_TREE_DEPTH) return
            count++
            val bounds = Rect().also { node.getBoundsInScreen(it) }
            val text = node.text?.toString().orEmpty()
            val desc = node.contentDescription?.toString().orEmpty()
            val id = node.viewIdResourceName.orEmpty()
            if (text.isNotBlank() || desc.isNotBlank() || node.isClickable || node.isEditable) {
                builder.append("  ".repeat(depth))
                if (text.isNotBlank()) builder.append("text=\"").append(text).append("\" ")
                if (desc.isNotBlank()) builder.append("desc=\"").append(desc).append("\" ")
                if (id.isNotBlank()) builder.append("id=").append(id).append(" ")
                builder.append("cls=").append(node.className?.toString()?.substringAfterLast('.')).append(" ")
                builder.append("bounds=").append(bounds.left).append(',').append(bounds.top)
                    .append('-').append(bounds.right).append(',').append(bounds.bottom).append(" ")
                if (node.isClickable) builder.append("clickable ")
                if (node.isEditable) builder.append("editable ")
                builder.append('\n')
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                try {
                    walk(child, depth + 1)
                } finally {
                    if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        @Suppress("DEPRECATION")
                        runCatching { child.recycle() }
                    }
                }
            }
        }
        try {
            walk(root, 0)
        } finally {
            if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                @Suppress("DEPRECATION")
                runCatching { root.recycle() }
            }
        }
        if (builder.isEmpty()) "（当前界面没有可读控件）" else builder.toString()
    }

    override suspend fun tap(x: Int, y: Int): Boolean = gesture { path -> path.moveTo(x.toFloat(), y.toFloat()) }

    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): Boolean = gesture(
        durationMs
    ) { path ->
        path.moveTo(x1.toFloat(), y1.toFloat())
        path.lineTo(x2.toFloat(), y2.toFloat())
    }

    override suspend fun longPress(x: Int, y: Int, durationMs: Int): Boolean = gesture(durationMs) { path ->
        path.moveTo(x.toFloat(), y.toFloat())
        path.lineTo(x.toFloat(), y.toFloat())
    }

    private suspend fun gesture(durationMs: Int = 60, path: (Path) -> Unit): Boolean = withContext(Dispatchers.Main) {
        val svc = service ?: return@withContext false
        // 敏感应用守卫：点击 / 滑动 / 长按一律不派发手势
        if (svc.isForegroundSensitive()) {
            lastBlockedReason = blockedMessage(svc)
            return@withContext false
        }
        lastBlockedReason = null
        val stroke = Path().also(path)
        val description = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(stroke, 0, durationMs.toLong().coerceAtLeast(30)))
            .build()
        val done = CompletableDeferred<Boolean>()
        val dispatched = runCatching {
            svc.dispatchGesture(
                description,
                object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        done.complete(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        done.complete(false)
                    }
                },
                null
            )
        }.getOrDefault(false)
        if (!dispatched) return@withContext false
        withTimeoutOrNull(durationMs + 1500L) { done.await() } ?: false
    }

    override suspend fun inputText(text: String): Boolean = withContext(Dispatchers.Main) {
        val svc = service ?: return@withContext false
        // 敏感应用守卫：不往敏感界面里写字（密码框输入一律拒绝）
        if (svc.isForegroundSensitive()) {
            lastBlockedReason = blockedMessage(svc)
            return@withContext false
        }
        lastBlockedReason = null
        val directFocus = svc.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        val root = if (directFocus == null) svc.rootInActiveWindow else null
        val target = directFocus ?: root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (target == null) {
            if (root != null && android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                @Suppress("DEPRECATION")
                runCatching { root.recycle() }
            }
            return@withContext false
        }
        try {
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } finally {
            if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                @Suppress("DEPRECATION")
                runCatching { target.recycle() }
                if (root != null && root !== target) {
                    @Suppress("DEPRECATION")
                    runCatching { root.recycle() }
                }
            }
        }
    }

    override suspend fun pressKey(key: String): Boolean = withContext(Dispatchers.Main) {
        val svc = service ?: return@withContext false
        // 注意：back/home/recents/notifications 是全局动作、不作用于当前窗口内容，
        // 因此敏感应用界面下依然放行——否则用户会被锁死在银行/密码管理器界面里出不来。
        val action = when (key.lowercase()) {
            "back" -> AccessibilityService.GLOBAL_ACTION_BACK
            "home" -> AccessibilityService.GLOBAL_ACTION_HOME
            "recents", "recent" -> AccessibilityService.GLOBAL_ACTION_RECENTS
            "notifications" -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
            else -> return@withContext false
        }
        svc.performGlobalAction(action)
    }

    override suspend fun launchApp(packageName: String): Boolean = withContext(Dispatchers.Main) {
        val svc = service ?: return@withContext false
        // 启动 App 只是拉起界面，不读屏也不操作当前窗口，故不做敏感拦截
        // （拉起后任何读屏/点击都会被 uiTree / gesture 的守卫挡下）。
        val intent = svc.packageManager.getLaunchIntentForPackage(packageName)
            ?: return@withContext false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return@withContext runCatching {
            svc.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    override suspend fun screenshot(): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val svc = service ?: return null
        // 敏感应用守卫：不截图（返回值只能是路径，失败统一用 null 表示，原因记在 lastBlockedReason）
        if (svc.isForegroundSensitive()) {
            lastBlockedReason = blockedMessage(svc)
            return null
        }
        lastBlockedReason = null
        val bitmap = kotlinx.coroutines.withTimeoutOrNull(10_000L) {
            suspendCancellableCoroutine<Bitmap?> { cont ->
            svc.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                svc.mainExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        val wrapped = runCatching {
                            Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                        }.getOrNull()
                        // 官方要求用后关闭：否则每次截屏漏一个 native buffer
                        runCatching { result.hardwareBuffer.close() }
                        if (cont.isActive) cont.resume(wrapped) else runCatching { wrapped?.recycle() }
                    }

                    override fun onFailure(errorCode: Int) {
                        if (cont.isActive) cont.resume(null)
                    }
                }
            )
            }
        }
        if (bitmap == null) return null
        // 回调跑在主线程：PNG 编码 + 写盘必须挪到 IO，否则整屏截图会卡住 UI
        return try {
            withContext(Dispatchers.IO) { savePng(bitmap) }
        } finally {
            bitmap.recycle()
        }
    }

    /** 敏感应用拦截文案：优先取本地化资源，资源不可用时退回代码内中文兜底。 */
    private fun blockedMessage(svc: AccessibilityService): String = runCatching {
        svc.getString(R.string.accessibility_guard_blocked_sensitive)
    }.getOrElse { SensitiveApps.BLOCKED_REASON_ZH }

    private fun savePng(bitmap: Bitmap): String? = runCatching {
        screenshotDir.mkdirs()
        screenshotDir.listFiles { f -> f.isFile && f.name.startsWith("shot-") && f.name.endsWith(".png") }
            ?.sortedByDescending { it.lastModified() }
            ?.drop(19)
            ?.forEach { runCatching { it.delete() } }
        val file = File(screenshotDir, "shot-${System.currentTimeMillis()}.png")
        val software = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && bitmap.config == Bitmap.Config.HARDWARE) {
            bitmap.copy(Bitmap.Config.ARGB_8888, false)
        } else {
            null
        }
        try {
            val target = software ?: bitmap
            val ok = file.outputStream().use { out -> target.compress(Bitmap.CompressFormat.PNG, 100, out) }
            if (ok) file.absolutePath else null
        } finally {
            software?.recycle()
        }
    }.getOrNull()

    private companion object {
        const val MAX_UI_TREE_DEPTH = 48
    }
}
