package com.mobileagent.device

import android.content.Context
import java.io.File

/** 选择可用的设备控制通道：Root（需显式开启）→ Shizuku → 无障碍。 */
class DeviceControllerProvider(
    private val context: Context,
    private val screenshotDir: File,
    private val rootPreferred: () -> Boolean = { false }
) {

    private val shizukuShellLazy = lazy { ShizukuShell(context) }
    private val shizukuShell: ShizukuShell get() = shizukuShellLazy.value
    private val rootShell by lazy { RootShell() }

    /**
     * 释放底层通道。
     *
     * Shizuku 的绑定是跨进程的：不解绑就一直挂着 ShellUserService，用户在系统里
     * 撤销授权或停用 Shizuku 后，旧绑定仍会让 `isReady()` 短暂为真。
     * 仅在已实例化过 ShizukuShell 时才解绑，避免 onStop 主线程无谓触发初始化与跨进程解绑。
     */
    fun release() {
        if (shizukuShellLazy.isInitialized()) {
            runCatching { shizukuShellLazy.value.release() }
        }
    }

    fun current(): DeviceController? {
        val preferRoot = rootPreferred()
        val suReady = if (preferRoot) rootShell.isReady() else false
        val channel = if (preferRoot && suReady) {
            DeviceChannel.ROOT
        } else {
            RootChannel.selectChannel(
                rootPreferred = preferRoot,
                suAvailable = suReady,
                shizukuReady = shizukuShell.isReady(),
                accessibilityReady = DeviceAccessibilityService.isConnected.value
            )
        }
        return when (channel) {
            DeviceChannel.ROOT -> ShellDeviceController(DeviceChannel.ROOT, rootShell, screenshotDir)
            DeviceChannel.SHIZUKU -> ShellDeviceController(DeviceChannel.SHIZUKU, shizukuShell, screenshotDir)
            DeviceChannel.ACCESSIBILITY -> AccessibilityDeviceController(screenshotDir)
            null -> null
        }
    }
}
