package com.mobileagent.model

import kotlin.math.roundToInt
import kotlinx.serialization.Serializable

/** 主题模式。放在 model 层：data/prefs 与 agent/tools 都要用，不能反过来依赖 ui。 */
@Serializable
enum class ThemeMode {
    SYSTEM,
    LIGHT,
    DARK;

    companion object {
        fun fromName(name: String?): ThemeMode =
            entries.firstOrNull { it.name == name } ?: SYSTEM
    }
}


/** Tolvik 品牌配色预设；AMOLED 仍通过独立开关控制背景策略。 */
@Serializable
enum class ThemePalette {
    PAPER,
    GRAPHITE,
    BAY,
    MIST,
    MOSS,
    CUSTOM;

    companion object {
        fun fromName(name: String?): ThemePalette =
            entries.firstOrNull { it.name == name } ?: PAPER
    }
}

/** 外观与消息显示偏好（设置 → 主题）。默认值＝改动前的表现。 */
@Serializable
data class ThemeCustomPalette(
    /** 主色种子：自动推导浅色/深色色阶。 */
    val seedHex: String = "#4055B5",
    /** 手动覆盖角色；未填写的角色继续由 seedHex 自动生成。 */
    val lightOverrides: Map<String, String> = emptyMap(),
    val darkOverrides: Map<String, String> = emptyMap()
)

/** 外观与消息显示偏好（设置 → 主题）。默认值＝改动前的表现。 */
data class ThemeSettings(
    val mode: ThemeMode = ThemeMode.SYSTEM,
    /** 品牌配色；动态取色开启时系统动态色优先。 */
    val palette: ThemePalette = ThemePalette.PAPER,
    /** 自定义色板：主色自动生成，其余角色可按浅色/深色单独覆盖。 */
    val customPalette: ThemeCustomPalette = ThemeCustomPalette(),
    /** Android 12+ 动态配色为显式可选项；默认使用 Tolvik 静态品牌配色。 */
    val dynamicColor: Boolean = false,
    /** 深色模式下背景与表面用纯黑（AMOLED）。 */
    val amoled: Boolean = false,
    /** 平滑输出：回答匀速逐字显现、末尾渐显并自动跟随；关闭则按到达的内容直接显示（原模式）。 */
    val smoothStream: Boolean = false,
    /** 消息头部显示模型名。 */
    val showModelName: Boolean = true,
    /** 是否显示消息用量统计行（tokens / 缓存 / 速度 / 耗时）。 */
    val showMessageMeta: Boolean = true,
    /** 消息头部显示时间。 */
    val showTimestamp: Boolean = true,
    /**
     * 显示任务进度条（执行中的「任务进度 · 第 x/y 步」）。
     *
     * 默认 true：老用户升级后行为不变。关掉只影响渲染，不清 planJson——
     * 步骤数据仍要喂给模型与通知，隐藏的只是「画不画这一块」。
     */
    val showTaskProgress: Boolean = true,
    /** 给「我」的消息显示头像。 */
    val showUserAvatar: Boolean = true,
    /** 消息气泡底色不透明度。 */
    val bubbleOpacity: Float = 1f,
    /** 聊天区字号缩放。 */
    val chatFontScale: Float = 1f,
    /** 发送超长文本时自动转为文档附件（默认关闭）。 */
    val autoConvertLongTextToDoc: Boolean = false,
    /** 自动转为文档附件的字符阈值（默认 2000 字符）。 */
    val longTextToDocThreshold: Int = AppearanceLimits.DEFAULT_LONG_TEXT_TO_DOC_THRESHOLD
)

/** 外观滑块的取值范围与显示格式（纯逻辑，便于单测）。 */
object AppearanceLimits {

    const val MIN_BUBBLE_OPACITY = 0.6f
    const val MAX_BUBBLE_OPACITY = 1f
    const val MIN_CHAT_FONT_SCALE = 0.85f
    const val MAX_CHAT_FONT_SCALE = 1.3f
    const val MIN_LONG_TEXT_TO_DOC_THRESHOLD = 500
    const val MAX_LONG_TEXT_TO_DOC_THRESHOLD = 10000
    const val DEFAULT_LONG_TEXT_TO_DOC_THRESHOLD = 2000
    const val LONG_TEXT_TO_DOC_STEP = 100

    fun clampBubbleOpacity(value: Float): Float =
        value.coerceIn(MIN_BUBBLE_OPACITY, MAX_BUBBLE_OPACITY)

    fun clampChatFontScale(value: Float): Float =
        value.coerceIn(MIN_CHAT_FONT_SCALE, MAX_CHAT_FONT_SCALE)

    fun clampLongTextToDocThreshold(value: Int): Int {
        val clamped = value.coerceIn(MIN_LONG_TEXT_TO_DOC_THRESHOLD, MAX_LONG_TEXT_TO_DOC_THRESHOLD)
        return ((clamped + LONG_TEXT_TO_DOC_STEP / 2) / LONG_TEXT_TO_DOC_STEP) * LONG_TEXT_TO_DOC_STEP
    }

    fun percent(value: Float): String = "${(value * 100).roundToInt()}%"
}
