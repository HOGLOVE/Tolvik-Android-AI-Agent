package com.mobileagent.device

import com.mobileagent.util.AppLog
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/**
 * 基于高权限 shell（Shizuku / Root）的设备控制：把各操作翻译成 shell 命令执行。
 *
 * 敏感应用守卫：Root / Shizuku 通道的优先级高于无障碍通道，且直接 `uiautomator dump` /
 * `screencap` / `input ...`，不经过 [DeviceAccessibilityService] 的节点树，因此必须在
 * 这一层自己拦截。前台包名由 [ForegroundPackageReader] 提供（带 1 秒缓存），命中
 * [SensitiveApps] 时直接返回失败，不执行原命令。
 */
class ShellDeviceController(
    override val channel: DeviceChannel,
    private val shell: ShellExecutor,
    private val screenshotDir: File,
    private val foreground: ForegroundPackageReader = ForegroundPackageReader(shell)
) : DeviceController {

    /**
     * 最近一次被敏感应用拦下的原因（中文），成功执行时清空。语义与
     * [AccessibilityDeviceController.lastBlockedReason] 一致：布尔型操作只能返回 false，
     * 上层要原因时读这里；读屏则直接把原因写进返回值。
     */
    @Volatile
    override var lastBlockedReason: String? = null
        private set

    override fun isReady(): Boolean = shell.isReady()

    override fun capabilities(): Set<DeviceCapability> = setOf(
        DeviceCapability.UI_TREE,
        DeviceCapability.GESTURE,
        DeviceCapability.TEXT_INPUT,
        DeviceCapability.KEYS,
        DeviceCapability.LAUNCH_APP,
        DeviceCapability.SCREENSHOT
    )

    override suspend fun uiTree(maxNodes: Int): String {
        // 敏感应用守卫：读屏泄露风险最高，强制刷新前台包名，命中则不 dump
        blockedReason(OP_UI_TREE, forceRefresh = true)?.let { return it }
        val dumpPath = "/data/local/tmp/.tolvik_ui_${UUID.randomUUID()}.xml"
        var completed = false
        return try {
            val (code, out) = shell.exec(DeviceShellCommands.dumpUi(dumpPath))
            completed = true
            if (out.isBlank() || (code != 0 && !out.contains("<hierarchy"))) {
                "（读取控件树失败：${out.take(200)}）"
            } else {
                DeviceShellCommands.compactUiXml(out, maxNodes)
            }
        } finally {
            if (!completed) {
                withContext(NonCancellable) {
                    if (shell.isReady()) runCatching { shell.exec("rm -f '$dumpPath'") }
                }
            }
        }
    }

    override suspend fun tap(x: Int, y: Int): Boolean {
        // 敏感应用守卫：点击 / 滑动 / 长按 / 输入一律不派发（与无障碍通道的 gesture 守卫对齐）
        if (blocked(OP_TAP)) return false
        return ok(DeviceShellCommands.tap(x, y))
    }

    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): Boolean {
        if (blocked(OP_SWIPE)) return false
        return ok(DeviceShellCommands.swipe(x1, y1, x2, y2, durationMs))
    }

    override suspend fun longPress(x: Int, y: Int, durationMs: Int): Boolean {
        if (blocked(OP_LONG_PRESS)) return false
        return ok(DeviceShellCommands.longPress(x, y, durationMs))
    }

    override suspend fun inputText(text: String): Boolean {
        // 敏感应用守卫：不往敏感界面里写字（密码框输入一律拒绝，强制刷新防 1 秒缓存滞后）
        if (blocked(OP_INPUT_TEXT, forceRefresh = true)) return false
        return ok(DeviceShellCommands.inputText(text))
    }

    override suspend fun pressKey(key: String): Boolean {
        // 注意：back/home/recents/notifications 是全局动作、不作用于当前窗口内容，
        // 因此敏感应用界面下依然放行——与 [AccessibilityDeviceController.pressKey] 保持一致，
        // 否则用户会被锁死在银行/密码管理器界面里出不来。
        // 这里不存在绕过：DeviceShellCommands.keyEvent 只映射这 4 个键，不接受任意 keycode/文本。
        val command = DeviceShellCommands.keyEvent(key) ?: return false
        return ok(command)
    }

    override suspend fun launchApp(packageName: String): Boolean {
        // 启动 App 只是拉起界面，不读屏也不操作当前窗口，故不做敏感拦截
        // （拉起后任何读屏/点击都会被 uiTree / gesture 的守卫挡下）。
        val command = DeviceShellCommands.launchApp(packageName) ?: return false
        val launched = ok(command)
        // 界面即将切换：立刻丢弃前台包名缓存，下一次操作必须重新读，别用旧包名放行
        if (launched) foreground.invalidate()
        return launched
    }

    override suspend fun screenshot(): String? {
        // 敏感应用守卫：不截图（返回值只能是路径，失败统一用 null，原因记在 lastBlockedReason）
        if (blocked(OP_SCREENSHOT, forceRefresh = true)) return null
        // Root 通道直接写到应用私有 screenshotDir，避免落地全局可读的 /sdcard；Shizuku(shell UID) 回落 /sdcard 但用全长 UUID 并立刻清理
        val usePrivate = channel == DeviceChannel.ROOT
        if (usePrivate) screenshotDir.mkdirs()
        val shotPath = if (usePrivate) {
            File(screenshotDir, ".tolvik_shot_${UUID.randomUUID()}.png").absolutePath
        } else {
            "/sdcard/.tolvik_shot_${UUID.randomUUID()}.png"
        }
        val source = File(shotPath)
        var createdRemoteShot = false
        return try {
            val (code, _) = shell.exec(DeviceShellCommands.screenshot(shotPath))
            if (code != 0) return null
            createdRemoteShot = true
            runCatching {
                screenshotDir.mkdirs()
                val target = File(screenshotDir, "shot-${System.currentTimeMillis()}-${SHOT_SEQ.incrementAndGet()}.png")
                if (usePrivate) {
                    if (!source.renameTo(target)) source.copyTo(target, overwrite = true)
                } else {
                    source.copyTo(target, overwrite = true)
                }
                screenshotDir.listFiles { f -> f.name.startsWith("shot-") && f.name.endsWith(".png") }
                    ?.sortedByDescending { it.lastModified() }
                    ?.drop(20)
                    ?.forEach { runCatching { it.delete() } }
                target.absolutePath
            }.getOrNull()
        } finally {
            withContext(NonCancellable) {
                val deletedLocally = runCatching { source.delete() }.getOrDefault(false)
                if ((!usePrivate || createdRemoteShot || source.exists()) && !deletedLocally && shell.isReady()) {
                    runCatching { shell.exec("rm -f '$shotPath'") }
                }
            }
        }
    }

    /**
     * 统一守卫：前台是敏感应用时返回中文拦截文案，否则 null。
     *
     * 前台包名读不到时 fail-open（[ForegroundPackageReader] 会记日志）：拿不到包名就拦死，
     * 会让 Root/Shizuku 通道上的设备自动化整体不可用，代价远大于这一次漏拦。
     */
    private suspend fun blockedReason(op: String, forceRefresh: Boolean = false): String? {
        val pkg = foreground.foregroundPackage(forceRefresh)
        if (!SensitiveApps.isSensitive(pkg)) {
            lastBlockedReason = null
            return null
        }
        val reason = SensitiveApps.BLOCKED_REASON_ZH
        lastBlockedReason = reason
        AppLog.info(TAG, "敏感应用守卫拦截 op=$op channel=$channel pkg=$pkg")
        return reason
    }

    private suspend fun blocked(op: String, forceRefresh: Boolean = false): Boolean =
        blockedReason(op, forceRefresh) != null

    private suspend fun ok(command: String): Boolean = shell.exec(command).first == 0

    private companion object {
        const val TAG = "ShellDeviceController"

        // 操作名，只用于日志定位拦截点
        const val OP_UI_TREE = "uiTree"
        const val OP_SCREENSHOT = "screenshot"
        const val OP_TAP = "tap"
        const val OP_SWIPE = "swipe"
        const val OP_LONG_PRESS = "longPress"
        const val OP_INPUT_TEXT = "inputText"
    }
}

private val SHOT_SEQ = java.util.concurrent.atomic.AtomicLong(0L)
