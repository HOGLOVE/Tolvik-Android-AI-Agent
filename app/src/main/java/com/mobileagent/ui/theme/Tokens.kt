package com.mobileagent.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Studio 统一间距令牌：新建布局优先复用 4/8/12/16/24/32dp，不改变现有页面密度。 */
object Spacing {
    val xs = 4.dp
    val sm = 8.dp
    val md = 12.dp
    val lg = 16.dp
    val xl = 24.dp
    val xxl = 32.dp

    /** 页面与列表行的水平边距：全应用统一取 lg（16dp），不再写 16/20dp 字面量。 */
    val page = lg
}

/** Studio 统一圆角：小控件 8dp、常规面板 12dp、重点容器 20dp、大输入面板 28dp。 */
object Radius {
    val sm = 8.dp
    val md = 12.dp
    val lg = 20.dp
    val xl = 28.dp
}

/** 克制动效时长（毫秒）；状态反馈优先短动效，避免装饰性循环动画。 */
object Motion {
    const val fast = 120
    const val normal = 220
    const val slow = 320
}

/**
 * 统一形状（Studio）：Material 组件按统一圆角取形。常规信息卡优先 12–20dp；28dp 主要留给大输入容器与大面板。
 */
val AppShapes: Shapes = Shapes(
    extraSmall = RoundedCornerShape(Radius.sm),
    small = RoundedCornerShape(Radius.sm),
    medium = RoundedCornerShape(Radius.md),
    large = RoundedCornerShape(Radius.lg),
    extraLarge = RoundedCornerShape(Radius.xl)
)

/**
 * 应用字体层级，在 Material3 默认上做少量收敛；沿用系统字体，不随 UI 改版打包额外字体。
 *
 * 不打包自定义字体（中文字体动辄数 MB，得不偿失），只收紧字重、行距与字距的层级：
 * 标题更实、正文更透气、小标签略放字距，让系统字体也读得出层次。
 */
val AppTypography: Typography = Typography().let { base ->
    base.copy(
        headlineSmall = base.headlineSmall.copy(fontWeight = FontWeight.SemiBold),
        titleLarge = base.titleLarge.copy(fontWeight = FontWeight.SemiBold),
        titleMedium = base.titleMedium.copy(fontWeight = FontWeight.SemiBold),
        titleSmall = base.titleSmall.copy(fontWeight = FontWeight.SemiBold),
        // 正文行高：长回答直接放在中性背景上，行距是重要的阅读呼吸感来源
        bodyLarge = base.bodyLarge.copy(lineHeight = 26.sp),
        bodyMedium = base.bodyMedium.copy(lineHeight = 22.sp),
        bodySmall = base.bodySmall.copy(lineHeight = 18.sp),
        labelLarge = base.labelLarge.copy(fontWeight = FontWeight.Medium),
        labelMedium = base.labelMedium.copy(letterSpacing = 0.2.sp),
        labelSmall = base.labelSmall.copy(letterSpacing = 0.3.sp)
    )
}
