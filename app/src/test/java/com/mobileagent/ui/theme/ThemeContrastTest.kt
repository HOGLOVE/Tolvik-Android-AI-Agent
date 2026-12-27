package com.mobileagent.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import com.mobileagent.model.ThemePalette
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

/**
 * 守住配色的可读性：正文类文字对比度 ≥ 4.5:1，轮廓线等界面元素 ≥ 3:1（WCAG AA）。
 * 改 [DarkScheme] / [LightScheme] 的色值后先跑这个测试。
 * 细描边 outlineVariant 另设下限：深 1.85 / 浅 1.55（对 background 与 surfaceContainerHigh）。
 */
class ThemeContrastTest {

    private companion object {
        // 细描边 outlineVariant 对背景、最亮卡片面层的最低对比度。
        // 目标最小值：深色 1.90、浅色 1.60，留 0.05 余量。
        const val OUTLINE_VARIANT_MIN_DARK = 1.85
        const val OUTLINE_VARIANT_MIN_LIGHT = 1.55
    }

    private fun channel(c: Float): Double {
        val v = c.toDouble()
        return if (v <= 0.03928) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
    }

    private fun luminance(color: Color): Double =
        0.2126 * channel(color.red) + 0.7152 * channel(color.green) + 0.0722 * channel(color.blue)

    private fun contrast(a: Color, b: Color): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }

    private fun assertText(name: String, fg: Color, bg: Color, min: Double = 4.5) {
        val ratio = contrast(fg, bg)
        assertTrue("$name 对比度 %.2f < %.1f".format(ratio, min), ratio >= min)
    }

    private fun checkScheme(label: String, s: ColorScheme) {
        // 正文与次要文字：落在背景、普通表面和各级容器上都要读得清。
        listOf(
            s.background,
            s.surface,
            s.surfaceVariant,
            s.surfaceContainerLowest,
            s.surfaceContainerLow,
            s.surfaceContainer,
            s.surfaceContainerHigh,
            s.surfaceContainerHighest
        ).forEachIndexed { i, bg ->
            assertText("$label onSurface/容器$i", s.onSurface, bg)
            assertText("$label onSurfaceVariant/容器$i", s.onSurfaceVariant, bg)
        }
        // 品牌与信息强调色会直接用作链接、短标签或图标，按小字号文本标准检查。
        listOf(s.background, s.surface, s.surfaceContainerHigh, s.surfaceContainerHighest).forEachIndexed { i, bg ->
            assertText("$label primary/容器$i", s.primary, bg)
            assertText("$label secondary/容器$i", s.secondary, bg)
        }
        // tertiary 是警告强调色；错误文本也要满足普通文本对比度。
        listOf(s.background, s.surface, s.surfaceContainerHigh).forEachIndexed { i, bg ->
            assertText("$label tertiary/容器$i", s.tertiary, bg)
            assertText("$label error/容器$i", s.error, bg)
        }
        assertText("$label onBackground/背景", s.onBackground, s.background)
        assertText("$label onSurfaceVariant/surfaceVariant", s.onSurfaceVariant, s.surfaceVariant)
        assertText("$label inverseOnSurface/inverseSurface", s.inverseOnSurface, s.inverseSurface)
        assertText("$label inversePrimary/inverseSurface", s.inversePrimary, s.inverseSurface)
        // 填充色上的文字。
        assertText("$label onPrimary/primary", s.onPrimary, s.primary)
        assertText("$label onSecondary/secondary", s.onSecondary, s.secondary)
        assertText("$label onTertiary/tertiary", s.onTertiary, s.tertiary)
        assertText("$label onError/error", s.onError, s.error)
        assertText("$label onPrimaryContainer/primaryContainer", s.onPrimaryContainer, s.primaryContainer)
        assertText("$label onSecondaryContainer/secondaryContainer", s.onSecondaryContainer, s.secondaryContainer)
        assertText("$label onTertiaryContainer/tertiaryContainer", s.onTertiaryContainer, s.tertiaryContainer)
        assertText("$label onErrorContainer/errorContainer", s.onErrorContainer, s.errorContainer)
        // 轮廓线：界面元素按 3:1。
        assertText("$label outline/背景", s.outline, s.background, min = 3.0)
        assertText("$label outline/卡片", s.outline, s.surfaceContainerHigh, min = 3.0)
        // 细描边：背景和最亮卡片面层两侧都要看得出来，且必须弱于 outline。
        val variantMin =
            if (luminance(s.background) < 0.5) OUTLINE_VARIANT_MIN_DARK else OUTLINE_VARIANT_MIN_LIGHT
        assertText("$label outlineVariant/背景", s.outlineVariant, s.background, min = variantMin)
        assertText("$label outlineVariant/卡片", s.outlineVariant, s.surfaceContainerHigh, min = variantMin)
        assertTrue(
            "$label outlineVariant 不应强于 outline",
            contrast(s.outlineVariant, s.surfaceContainerHigh) < contrast(s.outline, s.surfaceContainerHigh)
        )
    }

    private fun checkSemanticColors(label: String, colors: SemanticColors, s: ColorScheme) {
        assertText("$label success/背景", colors.success, s.background)
        assertText("$label success/卡片", colors.success, s.surfaceContainerHigh)
        assertText("$label warning/背景", colors.warning, s.background)
        assertText("$label warning/卡片", colors.warning, s.surfaceContainerHigh)
        assertText("$label info/背景", colors.info, s.background)
        assertText("$label info/卡片", colors.info, s.surfaceContainerHigh)
        assertText("$label onSuccessContainer", colors.onSuccessContainer, colors.successContainer)
        assertText("$label onWarningContainer", colors.onWarningContainer, colors.warningContainer)
        assertText("$label onInfoContainer", colors.onInfoContainer, colors.infoContainer)
    }

    private fun checkStatusPills(label: String, s: ColorScheme, semantic: SemanticColors) {
        assertText("$label running pill", s.primary, s.primaryContainer)
        assertText("$label done pill", semantic.success, semantic.successContainer)
        assertText("$label error pill", s.error, s.errorContainer)
        assertText("$label canceled pill", s.onSurfaceVariant, s.surfaceVariant)
    }

    @Test
    fun everyBrandPaletteMeetsContrastRequirementsInLightAndDarkModes() {
        ThemePalette.entries.forEach { palette ->
            val light = paletteLightScheme(palette)
            val dark = paletteDarkScheme(palette)
            checkScheme("${palette.name}/浅色", light)
            checkScheme("${palette.name}/深色", dark)
            checkSemanticColors("${palette.name}/浅色语义色", semanticColorsForScheme(light, dark = false), light)
            checkSemanticColors("${palette.name}/深色语义色", semanticColorsForScheme(dark, dark = true), dark)
            checkStatusPills("${palette.name}/浅色状态", light, semanticColorsForScheme(light, dark = false))
            checkStatusPills("${palette.name}/深色状态", dark, semanticColorsForScheme(dark, dark = true))
        }
    }

    @Test
    fun darkSchemeIsReadable() = checkScheme("深色", DarkScheme)

    @Test
    fun lightSchemeIsReadable() = checkScheme("浅色", LightScheme)

    @Test
    fun everyPaletteKeepsItsColorIdentityAndReadableLayersInAmoledMode() {
        ThemePalette.entries.forEach { palette ->
            val base = paletteDarkScheme(palette)
            val s = amoledScheme(base)
            assertTrue("${palette.name} AMOLED 背景非纯黑", s.background == Color.Black)
            assertTrue("${palette.name} AMOLED 表面非纯黑", s.surface == Color.Black)
            assertText("${palette.name} AMOLED onSurface/背景", s.onSurface, s.background)
            assertText("${palette.name} AMOLED onSurfaceVariant/最高表面", s.onSurfaceVariant, s.surfaceContainerHighest)
            assertText("${palette.name} AMOLED primary/背景", s.primary, s.background)
            assertText("${palette.name} AMOLED onSurface/最高表面", s.onSurface, s.surfaceContainerHighest)
            assertText("${palette.name} AMOLED outlineVariant/背景", s.outlineVariant, s.background, min = OUTLINE_VARIANT_MIN_DARK)
            assertText("${palette.name} AMOLED outlineVariant/卡片", s.outlineVariant, s.surfaceContainerHigh, min = OUTLINE_VARIANT_MIN_DARK)
            checkSemanticColors("${palette.name} AMOLED 语义色", DarkSemanticColors, s)
            checkStatusPills("${palette.name} AMOLED 状态标签", s, DarkSemanticColors)
            val lum = listOf(
                s.surfaceContainerLowest,
                s.surfaceContainerLow,
                s.surfaceContainer,
                s.surfaceContainerHigh,
                s.surfaceContainerHighest
            ).map { luminance(it) }
            assertTrue("${palette.name} AMOLED 表面层级未单调递增: $lum", lum.zipWithNext().all { (a, b) -> b > a })
            if (palette != ThemePalette.PAPER) {
                assertTrue("${palette.name} AMOLED 中性色意外退回暖棕", s.surfaceContainerHighest != amoledScheme(DarkScheme).surfaceContainerHighest)
            }
        }
    }

    @Test
    fun surfaceLayersGetProgressivelyLighterInDark() {
        // 深色靠色阶分层：容器越高越亮，否则卡片叠在背景上看不出层次
        val lum = listOf(
            DarkScheme.surfaceContainerLowest, DarkScheme.surfaceContainerLow, DarkScheme.surfaceContainer,
            DarkScheme.surfaceContainerHigh, DarkScheme.surfaceContainerHighest
        ).map { luminance(it) }
        assertTrue("深色表面色阶未单调递增: $lum", lum.zipWithNext().all { (a, b) -> b > a })
    }

    @Test
    fun semanticColorsRemainReadableAndConsistent() {
        checkSemanticColors("深色语义色", DarkSemanticColors, DarkScheme)
        checkSemanticColors("浅色语义色", LightSemanticColors, LightScheme)
        checkStatusPills("深色状态标签", DarkScheme, DarkSemanticColors)
        checkStatusPills("浅色状态标签", LightScheme, LightSemanticColors)
    }

    @Test
    fun lightSurfaceLayersGetProgressivelyDarker() {
        val lum = listOf(
            LightScheme.surfaceContainerLowest,
            LightScheme.surfaceContainerLow,
            LightScheme.surfaceContainer,
            LightScheme.surfaceContainerHigh,
            LightScheme.surfaceContainerHighest
        ).map { luminance(it) }
        assertTrue("浅色表面色阶未单调递减: $lum", lum.zipWithNext().all { (a, b) -> b < a })
    }

    @Test
    fun semanticWarningRoleIsNotUsedAsSuccessRole() {
        // 语义成功色应与警告色分离，避免只靠用户记忆颜色对应含义。
        assertTrue(DarkSemanticColors.success != DarkSemanticColors.warning)
        assertTrue(LightSemanticColors.success != LightSemanticColors.warning)
    }
}
