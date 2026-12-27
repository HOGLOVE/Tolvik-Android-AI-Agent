package com.mobileagent.device

import androidx.annotation.StringRes
import com.mobileagent.R

/** 设备操作通道。 */
enum class DeviceChannel(@StringRes val labelRes: Int) {
    ROOT(R.string.devlabel_channel_root),
    SHIZUKU(R.string.devlabel_channel_shizuku),
    ACCESSIBILITY(R.string.devlabel_channel_accessibility)
}

/** 通道能力。 */
enum class DeviceCapability(@StringRes val labelRes: Int) {
    UI_TREE(R.string.devlabel_cap_ui_tree),
    GESTURE(R.string.devlabel_cap_gesture),
    TEXT_INPUT(R.string.devlabel_cap_text_input),
    KEYS(R.string.devlabel_cap_keys),
    LAUNCH_APP(R.string.devlabel_cap_launch_app),
    SCREENSHOT(R.string.devlabel_cap_screenshot)
}

/** 手机操作通道的统一抽象（Root / Shizuku / 无障碍各自实现）。 */
interface DeviceController {
    val channel: DeviceChannel

    fun capabilities(): Set<DeviceCapability>

    fun isReady(): Boolean

    /** 当前界面控件树（文本形式，供模型阅读）。 */
    suspend fun uiTree(maxNodes: Int = 400): String

    suspend fun tap(x: Int, y: Int): Boolean

    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): Boolean

    suspend fun longPress(x: Int, y: Int, durationMs: Int): Boolean

    suspend fun inputText(text: String): Boolean

    /** key: back / home / recents / notifications。 */
    suspend fun pressKey(key: String): Boolean

    suspend fun launchApp(packageName: String): Boolean

    /** 截屏并保存到应用内，返回文件路径。 */
    suspend fun screenshot(): String?

    /** 最近一次因敏感应用守卫等原因拦截操作的具体说明（无拦截时为 null）。 */
    val lastBlockedReason: String?
        get() = null
}
