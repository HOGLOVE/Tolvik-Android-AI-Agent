package com.mobileagent.device

import java.io.File

/** Root 通道的探测与通道选择：纯逻辑，便于单测。 */
object RootChannel {

    /**
     * 常见的 su 安装位置。存在只说明「可能已 root」——真正的授权验证要跑 `su -c id`，
     * 那会拉起授权弹窗，不能放在每次工具调用都会走的通道探测里。
     */
    fun suCandidates(): List<String> = listOf(
        "/system/bin/su",
        "/system/xbin/su",
        "/sbin/su",
        "/su/bin/su",
        "/debug_ramdisk/su"
    )

    fun suLikelyAvailable(probe: (String) -> Boolean = { File(it).exists() }): Boolean =
        suCandidates().any(probe)

    /** 自检输出是否表明拿到了 root 身份（如 `uid=0(root) gid=0(root) ...`）。 */
    fun isRootId(output: String): Boolean = output.contains(Regex("uid=0\\b"))

    /** 通道优先级：显式偏好 Root（且检测到 su）→ Shizuku → 无障碍。 */
    fun selectChannel(
        rootPreferred: Boolean,
        suAvailable: Boolean,
        shizukuReady: Boolean,
        accessibilityReady: Boolean
    ): DeviceChannel? = when {
        rootPreferred && suAvailable -> DeviceChannel.ROOT
        shizukuReady -> DeviceChannel.SHIZUKU
        accessibilityReady -> DeviceChannel.ACCESSIBILITY
        else -> null
    }
}
