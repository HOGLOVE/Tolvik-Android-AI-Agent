package com.mobileagent.ui.chat.components

/**
 * 消息气泡的外观取向。
 *
 * 抽成纯数据 + 纯函数，是为了让「底色取向 / 高亮方式 / 宽度占比」这些决定
 * 能在 Compose 之外单测；Composable 只负责把它们映射到 MaterialTheme 上。
 */
internal enum class BubbleSide { USER, ASSISTANT }

/** 气泡底色取向，由调用方映射到 colorScheme 的具体颜色。 */
internal enum class BubbleFill { PRIMARY_CONTAINER, SURFACE_CONTAINER, NONE }

/**
 * @param widthFraction null＝包裹内容宽度；非 null＝占可用宽度的比例。
 * @param outlineWidthDp 0f 表示不描边（方向 B 后仅保留字段兼容旧签名，正常恒为 0f）。
 * @param highlightTint 高亮（从搜索结果定位到某条消息）时用 primary 半透明底色代替描边——
 *   助手消息已无容器可描边，改走底色高亮。
 */
internal data class BubbleSpec(
    val widthFraction: Float?,
    val fill: BubbleFill,
    val outlineWidthDp: Float,
    val highlightTint: Boolean = false
)

internal object BubbleStyle {
    /**
     * 方向 B（无底派）：助手消息去掉容器直接坐在背景上，层次交给排版与局部容器，
     * 因此宽度回到全宽；用户气泡保持包内容宽度不变。
     */
    const val ASSISTANT_WIDTH_FRACTION = 1.0f

    /** 用户消息气泡的最大内容宽度；短消息自然收缩，长消息在此宽度内换行。 */
    const val USER_MAX_WIDTH_DP = 420

    /** 展开窗口上的助手正文最大阅读宽度；手机上仍占满聊天内容列。 */
    const val ASSISTANT_MAX_WIDTH_DP = 820

    /**
     * 用户气泡：包内容宽度 + primaryContainer，任何情况下不描边、不高亮染色
     * （搜索定位高亮只作用于助手内容区）。
     *
     * 助手气泡：全宽 + 无底色（[BubbleFill.NONE]），平时不高亮；
     * 被搜索定位时 [BubbleSpec.highlightTint] 置位，由界面画 primary 10% 圆角底。
     */
    fun spec(side: BubbleSide, highlighted: Boolean): BubbleSpec = when (side) {
        BubbleSide.USER -> BubbleSpec(
            widthFraction = null,
            fill = BubbleFill.PRIMARY_CONTAINER,
            outlineWidthDp = 0f
        )

        BubbleSide.ASSISTANT -> BubbleSpec(
            widthFraction = ASSISTANT_WIDTH_FRACTION,
            fill = BubbleFill.NONE,
            outlineWidthDp = 0f,
            highlightTint = highlighted
        )
    }

    /**
     * 中间轮叙述的行数上限：这轮通常只有一两句，但模型偶尔会整段贴代码/表格；
     * 不限行会把回答顶出屏幕。想看全文可以长按复制（或看最终回答里的完整版）。
     */
    const val NARRATION_MAX_LINES = 6
}
