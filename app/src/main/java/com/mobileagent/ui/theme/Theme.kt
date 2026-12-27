package com.mobileagent.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import com.mobileagent.model.ThemeMode
import com.mobileagent.model.ThemePalette
import com.mobileagent.model.ThemeSettings
import com.mobileagent.model.ThemeCustomPalette
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf

/**
 * Tolvik 品牌配色：五套可选主题分别定义强调色与中性色阶，语义状态色保持独立。
 *
 * 颜色职责：primary 用于主要动作/选中/链接；secondary 用于次级信息；tertiary 用于强调。
 * 成功/警告/信息状态由固定的 LocalSemanticColors 提供，避免品牌色切换改变状态含义。
 * 表面层级依靠明度区分，ThemeContrastTest 覆盖文字、容器、强调色和状态色组合。
 *
 * 默认动态配色关闭；用户显式开启时仍使用 Android 12+ 系统动态色。surfaceTint 始终与
 * 背景协调，避免 tonal elevation 将品牌色扩散到所有浮层。
 */
/** 默认纸感暖白/暖炭黑配色。 */
internal val DarkScheme = darkColorScheme(
    primary = Color(0xFFE6A17E),
    onPrimary = Color(0xFF31170D),
    primaryContainer = Color(0xFF5A3425),
    onPrimaryContainer = Color(0xFFF9DED0),
    inversePrimary = Color(0xFF8A452A),
    secondary = Color(0xFFC2B49F),
    onSecondary = Color(0xFF2B231B),
    secondaryContainer = Color(0xFF473D33),
    onSecondaryContainer = Color(0xFFF2E7D9),
    tertiary = Color(0xFFE6BD76),
    onTertiary = Color(0xFF352309),
    tertiaryContainer = Color(0xFF4C3B20),
    onTertiaryContainer = Color(0xFFFFE7BE),
    background = Color(0xFF1C1916),
    onBackground = Color(0xFFF4EADF),
    surface = Color(0xFF24201C),
    onSurface = Color(0xFFF4EADF),
    surfaceVariant = Color(0xFF342D27),
    onSurfaceVariant = Color(0xFFC8B8AA),
    surfaceTint = Color(0xFF1C1916),
    inverseSurface = Color(0xFFF4EADF),
    inverseOnSurface = Color(0xFF24201C),
    surfaceDim = Color(0xFF171310),
    surfaceBright = Color(0xFF4A3E34),
    surfaceContainerLowest = Color(0xFF171310),
    surfaceContainerLow = Color(0xFF211C18),
    surfaceContainer = Color(0xFF29231E),
    surfaceContainerHigh = Color(0xFF332A24),
    surfaceContainerHighest = Color(0xFF3D322A),
    outline = Color(0xFFB49B88),
    outlineVariant = Color(0xFF635346),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6)
)

/** 默认纸感暖白配色。 */
internal val LightScheme = lightColorScheme(
    primary = Color(0xFF8A452A),
    onPrimary = Color(0xFFFFF8F1),
    primaryContainer = Color(0xFFF2D8C8),
    onPrimaryContainer = Color(0xFF572816),
    inversePrimary = Color(0xFFE6A17E),
    secondary = Color(0xFF5E5248),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE9DED1),
    onSecondaryContainer = Color(0xFF30251D),
    tertiary = Color(0xFF82550D),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFF3E3C4),
    onTertiaryContainer = Color(0xFF452A00),
    background = Color(0xFFF6F0E8),
    onBackground = Color(0xFF2B211B),
    surface = Color(0xFFFFF9F2),
    onSurface = Color(0xFF2B211B),
    surfaceVariant = Color(0xFFEFE4D9),
    onSurfaceVariant = Color(0xFF65544A),
    surfaceTint = Color(0xFFF6F0E8),
    inverseSurface = Color(0xFF2B211B),
    inverseOnSurface = Color(0xFFFFF9F2),
    surfaceDim = Color(0xFFE6DCD1),
    surfaceBright = Color(0xFFFFF9F2),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF8F1E9),
    surfaceContainer = Color(0xFFEFE4D9),
    surfaceContainerHigh = Color(0xFFE7DBCF),
    surfaceContainerHighest = Color(0xFFDED1C4),
    outline = Color(0xFF7C6759),
    outlineVariant = Color(0xFFC0AC9A),
    error = Color(0xFFB3261E),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFCE1DF),
    onErrorContainer = Color(0xFF410E0B)
)

/** 将品牌预设映射到 Material 3 色彩角色；各套配色都拥有独立的中性色阶。 */
internal fun paletteLightScheme(
    palette: ThemePalette,
    customPalette: ThemeCustomPalette = ThemeCustomPalette()
): androidx.compose.material3.ColorScheme = when (palette) {
    ThemePalette.CUSTOM -> customPaletteScheme(customPalette, dark = false)
    ThemePalette.PAPER -> LightScheme
    ThemePalette.GRAPHITE -> LightScheme.copy(
        primary = Color(0xFF34566F), onPrimary = Color.White,
        primaryContainer = Color(0xFFD8E7F0), onPrimaryContainer = Color(0xFF193548),
        inversePrimary = Color(0xFFA6C8DF),
        secondary = Color(0xFF4B626E), onSecondary = Color.White,
        secondaryContainer = Color(0xFFE0E9EE), onSecondaryContainer = Color(0xFF253943),
        tertiary = Color(0xFF79500F), onTertiary = Color.White,
        tertiaryContainer = Color(0xFFF2E2C5), onTertiaryContainer = Color(0xFF4A2E00),
        background = Color(0xFFF1F4F6), onBackground = Color(0xFF1C2931),
        surface = Color(0xFFF9FBFC), onSurface = Color(0xFF1C2931),
        surfaceVariant = Color(0xFFE4EBEF), onSurfaceVariant = Color(0xFF4A5A64),
        surfaceTint = Color(0xFFF1F4F6), inverseSurface = Color(0xFF1C2931),
        inverseOnSurface = Color(0xFFF9FBFC), surfaceDim = Color(0xFFE0E7EB),
        surfaceBright = Color(0xFFF9FBFC), surfaceContainerLowest = Color.White,
        surfaceContainerLow = Color(0xFFF5F8FA), surfaceContainer = Color(0xFFEBF0F3),
        surfaceContainerHigh = Color(0xFFE0E8EC), surfaceContainerHighest = Color(0xFFD5DFE5),
        outline = Color(0xFF53656F), outlineVariant = Color(0xFFAABAC2)
    )
    ThemePalette.BAY -> LightScheme.copy(
        primary = Color(0xFF28685F), onPrimary = Color.White,
        primaryContainer = Color(0xFFD0EAE3), onPrimaryContainer = Color(0xFF143D36),
        inversePrimary = Color(0xFF91D0C2),
        secondary = Color(0xFF49645D), onSecondary = Color.White,
        secondaryContainer = Color(0xFFE0ECE7), onSecondaryContainer = Color(0xFF263D37),
        tertiary = Color(0xFF79500F), onTertiary = Color.White,
        tertiaryContainer = Color(0xFFF2E2C5), onTertiaryContainer = Color(0xFF4A2E00),
        background = Color(0xFFF0F6F3), onBackground = Color(0xFF1B2D28),
        surface = Color(0xFFFAFCFB), onSurface = Color(0xFF1B2D28),
        surfaceVariant = Color(0xFFE2ECE7), onSurfaceVariant = Color(0xFF435A52),
        surfaceTint = Color(0xFFF0F6F3), inverseSurface = Color(0xFF1B2D28),
        inverseOnSurface = Color(0xFFFAFCFB), surfaceDim = Color(0xFFDCE8E2),
        surfaceBright = Color(0xFFFAFCFB), surfaceContainerLowest = Color.White,
        surfaceContainerLow = Color(0xFFF5F9F6), surfaceContainer = Color(0xFFEAF2ED),
        surfaceContainerHigh = Color(0xFFDFEAE4), surfaceContainerHighest = Color(0xFFD3E1D9),
        outline = Color(0xFF526A60), outlineVariant = Color(0xFFA6BEB1)
    )
    ThemePalette.MIST -> LightScheme.copy(
        primary = Color(0xFF66518A), onPrimary = Color.White,
        primaryContainer = Color(0xFFE7DDF3), onPrimaryContainer = Color(0xFF332349),
        inversePrimary = Color(0xFFCAB8E7),
        secondary = Color(0xFF62556F), onSecondary = Color.White,
        secondaryContainer = Color(0xFFECE5F1), onSecondaryContainer = Color(0xFF392F43),
        tertiary = Color(0xFF79500F), onTertiary = Color.White,
        tertiaryContainer = Color(0xFFF2E2C5), onTertiaryContainer = Color(0xFF4A2E00),
        background = Color(0xFFF3F0F7), onBackground = Color(0xFF292333),
        surface = Color(0xFFFBF9FD), onSurface = Color(0xFF292333),
        surfaceVariant = Color(0xFFEAE4F0), onSurfaceVariant = Color(0xFF554B60),
        surfaceTint = Color(0xFFF3F0F7), inverseSurface = Color(0xFF292333),
        inverseOnSurface = Color(0xFFFBF9FD), surfaceDim = Color(0xFFE4DFEA),
        surfaceBright = Color(0xFFFBF9FD), surfaceContainerLowest = Color.White,
        surfaceContainerLow = Color(0xFFF8F5FB), surfaceContainer = Color(0xFFEFEAF4),
        surfaceContainerHigh = Color(0xFFE5DEED), surfaceContainerHighest = Color(0xFFDAD2E4),
        outline = Color(0xFF655A70), outlineVariant = Color(0xFFBAAEC6)
    )
    ThemePalette.MOSS -> LightScheme.copy(
        primary = Color(0xFF4A6336), onPrimary = Color.White,
        primaryContainer = Color(0xFFE2EBCF), onPrimaryContainer = Color(0xFF2B3B20),
        inversePrimary = Color(0xFFBDD69E),
        secondary = Color(0xFF4F6142), onSecondary = Color.White,
        secondaryContainer = Color(0xFFE7EDDC), onSecondaryContainer = Color(0xFF303B27),
        tertiary = Color(0xFF79500F), onTertiary = Color.White,
        tertiaryContainer = Color(0xFFF2E2C5), onTertiaryContainer = Color(0xFF4A2E00),
        background = Color(0xFFF2F5ED), onBackground = Color(0xFF293124),
        surface = Color(0xFFFAFCF7), onSurface = Color(0xFF293124),
        surfaceVariant = Color(0xFFE6ECD9), onSurfaceVariant = Color(0xFF505B43),
        surfaceTint = Color(0xFFF2F5ED), inverseSurface = Color(0xFF293124),
        inverseOnSurface = Color(0xFFFAFCF7), surfaceDim = Color(0xFFE1E8D6),
        surfaceBright = Color(0xFFFAFCF7), surfaceContainerLowest = Color.White,
        surfaceContainerLow = Color(0xFFF6F9F1), surfaceContainer = Color(0xFFEDF2E5),
        surfaceContainerHigh = Color(0xFFE3EAD8), surfaceContainerHighest = Color(0xFFD8E1CA),
        outline = Color(0xFF5B684E), outlineVariant = Color(0xFFAEBD9B)
    )
}

internal fun paletteDarkScheme(
    palette: ThemePalette,
    customPalette: ThemeCustomPalette = ThemeCustomPalette()
): androidx.compose.material3.ColorScheme = when (palette) {
    ThemePalette.CUSTOM -> customPaletteScheme(customPalette, dark = true)
    ThemePalette.PAPER -> DarkScheme
    ThemePalette.GRAPHITE -> DarkScheme.copy(
        primary = Color(0xFFA6C8DF), onPrimary = Color(0xFF172F40),
        primaryContainer = Color(0xFF2B4A5F), onPrimaryContainer = Color(0xFFE0F1FB),
        inversePrimary = Color(0xFF34566F),
        secondary = Color(0xFFBDCED7), onSecondary = Color(0xFF273943),
        secondaryContainer = Color(0xFF354852), onSecondaryContainer = Color(0xFFE0EAF0),
        tertiary = Color(0xFFE8C27E), onTertiary = Color(0xFF3B2B0D),
        tertiaryContainer = Color(0xFF57421F), onTertiaryContainer = Color(0xFFFFEAC4),
        background = Color(0xFF141B20), onBackground = Color(0xFFE8EEF2),
        surface = Color(0xFF1C242A), onSurface = Color(0xFFE8EEF2),
        surfaceVariant = Color(0xFF29343B), onSurfaceVariant = Color(0xFFC0CBD1),
        surfaceTint = Color(0xFF141B20), inverseSurface = Color(0xFFE8EEF2),
        inverseOnSurface = Color(0xFF1C242A), surfaceDim = Color(0xFF10161A),
        surfaceBright = Color(0xFF414D55), surfaceContainerLowest = Color(0xFF10161A),
        surfaceContainerLow = Color(0xFF182127), surfaceContainer = Color(0xFF202A31),
        surfaceContainerHigh = Color(0xFF2A353D), surfaceContainerHighest = Color(0xFF35424A),
        outline = Color(0xFF91A0A8), outlineVariant = Color(0xFF516069)
    )
    ThemePalette.BAY -> DarkScheme.copy(
        primary = Color(0xFF91D0C2), onPrimary = Color(0xFF123B34),
        primaryContainer = Color(0xFF24564D), onPrimaryContainer = Color(0xFFD2F2EA),
        inversePrimary = Color(0xFF28685F),
        secondary = Color(0xFFB8D0C8), onSecondary = Color(0xFF263D37),
        secondaryContainer = Color(0xFF344E46), onSecondaryContainer = Color(0xFFE0EEE8),
        tertiary = Color(0xFFE8C27E), onTertiary = Color(0xFF3B2B0D),
        tertiaryContainer = Color(0xFF57421F), onTertiaryContainer = Color(0xFFFFEAC4),
        background = Color(0xFF141D1A), onBackground = Color(0xFFE6F0EB),
        surface = Color(0xFF1B2722), onSurface = Color(0xFFE6F0EB),
        surfaceVariant = Color(0xFF293832), onSurfaceVariant = Color(0xFFBED0C7),
        surfaceTint = Color(0xFF141D1A), inverseSurface = Color(0xFFE6F0EB),
        inverseOnSurface = Color(0xFF1B2722), surfaceDim = Color(0xFF101713),
        surfaceBright = Color(0xFF405149), surfaceContainerLowest = Color(0xFF101713),
        surfaceContainerLow = Color(0xFF17221D), surfaceContainer = Color(0xFF202D27),
        surfaceContainerHigh = Color(0xFF2B3932), surfaceContainerHighest = Color(0xFF36463E),
        outline = Color(0xFF8EA69B), outlineVariant = Color(0xFF506459)
    )
    ThemePalette.MIST -> DarkScheme.copy(
        primary = Color(0xFFCAB8E7), onPrimary = Color(0xFF35264B),
        primaryContainer = Color(0xFF55416F), onPrimaryContainer = Color(0xFFF1E9FC),
        inversePrimary = Color(0xFF66518A),
        secondary = Color(0xFFD0C3DF), onSecondary = Color(0xFF392F43),
        secondaryContainer = Color(0xFF4C4058), onSecondaryContainer = Color(0xFFECE5F5),
        tertiary = Color(0xFFE8C27E), onTertiary = Color(0xFF3B2B0D),
        tertiaryContainer = Color(0xFF57421F), onTertiaryContainer = Color(0xFFFFEAC4),
        background = Color(0xFF1B1720), onBackground = Color(0xFFF0EAF5),
        surface = Color(0xFF24202A), onSurface = Color(0xFFF0EAF5),
        surfaceVariant = Color(0xFF332C3B), onSurfaceVariant = Color(0xFFCFC4D9),
        surfaceTint = Color(0xFF1B1720), inverseSurface = Color(0xFFF0EAF5),
        inverseOnSurface = Color(0xFF24202A), surfaceDim = Color(0xFF15121A),
        surfaceBright = Color(0xFF494052), surfaceContainerLowest = Color(0xFF15121A),
        surfaceContainerLow = Color(0xFF201B28), surfaceContainer = Color(0xFF292331),
        surfaceContainerHigh = Color(0xFF332C3C), surfaceContainerHighest = Color(0xFF3E3648),
        outline = Color(0xFFA99BB8), outlineVariant = Color(0xFF60546B)
    )
    ThemePalette.MOSS -> DarkScheme.copy(
        primary = Color(0xFFBDD69E), onPrimary = Color(0xFF293A1E),
        primaryContainer = Color(0xFF465A34), onPrimaryContainer = Color(0xFFE7F2D9),
        inversePrimary = Color(0xFF526B3D),
        secondary = Color(0xFFC5D2B4), onSecondary = Color(0xFF303B27),
        secondaryContainer = Color(0xFF414E35), onSecondaryContainer = Color(0xFFE8EEDC),
        tertiary = Color(0xFFE8C27E), onTertiary = Color(0xFF3B2B0D),
        tertiaryContainer = Color(0xFF57421F), onTertiaryContainer = Color(0xFFFFEAC4),
        background = Color(0xFF171D14), onBackground = Color(0xFFEDF2E7),
        surface = Color(0xFF20281B), onSurface = Color(0xFFEDF2E7),
        surfaceVariant = Color(0xFF2E3827), onSurfaceVariant = Color(0xFFC8D2BA),
        surfaceTint = Color(0xFF171D14), inverseSurface = Color(0xFFEDF2E7),
        inverseOnSurface = Color(0xFF20281B), surfaceDim = Color(0xFF11160F),
        surfaceBright = Color(0xFF46513C), surfaceContainerLowest = Color(0xFF11160F),
        surfaceContainerLow = Color(0xFF1B2417), surfaceContainer = Color(0xFF252F20),
        surfaceContainerHigh = Color(0xFF303B29), surfaceContainerHighest = Color(0xFF3B4733),
        outline = Color(0xFF9BA98C), outlineVariant = Color(0xFF57664B)
    )
}


/** 将自动生成/手动覆盖的六个自定义角色映射到完整 Material 3 色阶。 */
private fun customPaletteScheme(
    palette: ThemeCustomPalette,
    dark: Boolean
): androidx.compose.material3.ColorScheme {
    val colors = ThemeColorGenerator.generate(palette, dark)
    fun color(role: String): Color = Color(colors.getValue(role))
    val base = if (dark) DarkScheme else LightScheme
    return base.copy(
        primary = color(ThemeColorGenerator.PRIMARY),
        onPrimary = color("onPrimary"),
        primaryContainer = color("primaryContainer"),
        onPrimaryContainer = color("onPrimaryContainer"),
        inversePrimary = color("inversePrimary"),
        secondary = color(ThemeColorGenerator.SECONDARY),
        onSecondary = color("onSecondary"),
        secondaryContainer = color("secondaryContainer"),
        onSecondaryContainer = color("onSecondaryContainer"),
        tertiary = color("tertiary"),
        onTertiary = color("onTertiary"),
        tertiaryContainer = color("tertiaryContainer"),
        onTertiaryContainer = color("onTertiaryContainer"),
        background = color(ThemeColorGenerator.BACKGROUND),
        onBackground = color("onBackground"),
        surface = color(ThemeColorGenerator.SURFACE),
        onSurface = color("onSurface"),
        surfaceVariant = color("surfaceVariant"),
        onSurfaceVariant = color("onSurfaceVariant"),
        surfaceTint = color("surfaceTint"),
        inverseSurface = color("inverseSurface"),
        inverseOnSurface = color("inverseOnSurface"),
        surfaceDim = color("surfaceDim"),
        surfaceBright = color("surfaceBright"),
        surfaceContainerLowest = color("surfaceContainerLowest"),
        surfaceContainerLow = color("surfaceContainerLow"),
        surfaceContainer = color("surfaceContainer"),
        surfaceContainerHigh = color("surfaceContainerHigh"),
        surfaceContainerHighest = color("surfaceContainerHighest"),
        outline = color("outline"),
        outlineVariant = color("outlineVariant"),
        error = color("error"),
        onError = color("onError"),
        errorContainer = color("errorContainer"),
        onErrorContainer = color("onErrorContainer")
    )
}

/** 语义状态色：不随品牌预设/动态取色变化，保证状态含义稳定。 */
internal data class SemanticColors(
    val success: Color,
    val successContainer: Color,
    val onSuccessContainer: Color,
    val warning: Color,
    val warningContainer: Color,
    val onWarningContainer: Color,
    val info: Color,
    val infoContainer: Color,
    val onInfoContainer: Color
)

internal val DarkSemanticColors = SemanticColors(
    success = Color(0xFF8BCDA8),
    successContainer = Color(0xFF234333),
    onSuccessContainer = Color(0xFFD2F3DF),
    warning = Color(0xFFE6BD76),
    warningContainer = Color(0xFF4C3B20),
    onWarningContainer = Color(0xFFFFE7BE),
    info = Color(0xFFC2B49F),
    infoContainer = Color(0xFF473D33),
    onInfoContainer = Color(0xFFF2E7D9)
)

internal val LightSemanticColors = SemanticColors(
    success = Color(0xFF286B4B),
    successContainer = Color(0xFFD8F2E3),
    onSuccessContainer = Color(0xFF174A32),
    warning = Color(0xFF82550D),
    warningContainer = Color(0xFFF3E3C4),
    onWarningContainer = Color(0xFF452A00),
    info = Color(0xFF5E5248),
    infoContainer = Color(0xFFE9DED1),
    onInfoContainer = Color(0xFF30251D)
)

internal fun semanticColorsForScheme(
    @Suppress("UNUSED_PARAMETER") scheme: androidx.compose.material3.ColorScheme,
    dark: Boolean
): SemanticColors = if (dark) DarkSemanticColors else LightSemanticColors

internal val LocalSemanticColors = staticCompositionLocalOf { LightSemanticColors }

/**
 * 「平滑输出」是否开启（外观设置里的开关）。聊天页的流式文字据此决定是否按平稳节奏逐步显现。
 * 放在主题里下发，避免把开关一路当参数传过所有聊天组件。
 */
val LocalSmoothStream = staticCompositionLocalOf { false }

/**
 * AMOLED 纯黑：背景与最低层表面纯黑，其余层级从当前深色配色按比例压暗，
 * 让石墨/蓝绿/紫雾/苔绿在 AMOLED 下仍保持各自的中性色相，而不是回退到暖棕色。
 */
private fun Color.amoledShade(factor: Float): Color = Color(
    red = red * factor,
    green = green * factor,
    blue = blue * factor,
    alpha = alpha
)

internal fun amoledScheme(base: androidx.compose.material3.ColorScheme): androidx.compose.material3.ColorScheme =
    base.copy(
        background = Color.Black,
        surface = Color.Black,
        surfaceTint = Color.Black,
        surfaceDim = Color.Black,
        surfaceBright = base.surfaceBright.amoledShade(0.72f),
        surfaceContainerLowest = Color.Black,
        surfaceContainerLow = base.surfaceContainerLow.amoledShade(0.34f),
        surfaceContainer = base.surfaceContainer.amoledShade(0.40f),
        surfaceContainerHigh = base.surfaceContainerHigh.amoledShade(0.46f),
        surfaceContainerHighest = base.surfaceContainerHighest.amoledShade(0.52f),
        surfaceVariant = base.surfaceVariant.amoledShade(0.44f),
        outlineVariant = base.outlineVariant.amoledShade(0.82f)
    )

@Composable
fun MobileAgentTheme(
    settings: ThemeSettings = ThemeSettings(),
    content: @Composable () -> Unit
) {
    val darkTheme = when (settings.mode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }

    val supportsDynamic = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val context = LocalContext.current
    val base = if (settings.dynamicColor && supportsDynamic) {
        if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    } else {
        androidx.compose.runtime.remember(settings.palette, settings.customPalette, darkTheme) {
            if (darkTheme) paletteDarkScheme(settings.palette, settings.customPalette)
            else paletteLightScheme(settings.palette, settings.customPalette)
        }
    }
    // AMOLED 只压背景与中性表面，保留用户当前选中的品牌强调色。
    val colorScheme = androidx.compose.runtime.remember(base, darkTheme, settings.amoled) {
        if (darkTheme && settings.amoled) amoledScheme(base) else base
    }
    val semanticColors = androidx.compose.runtime.remember(colorScheme, darkTheme) {
        semanticColorsForScheme(colorScheme, darkTheme)
    }

    MaterialTheme(
        colorScheme = colorScheme,
        typography = AppTypography,
        shapes = AppShapes,
        content = {
            CompositionLocalProvider(
                LocalSmoothStream provides settings.smoothStream,
                LocalSemanticColors provides semanticColors
            ) {
                content()
            }
        }
    )
}
