package com.mobileagent.ui.theme

import com.mobileagent.model.ThemeCustomPalette
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * B+C 自定义色板的纯 Kotlin 色彩引擎：
 * - C：由一个主色种子生成浅色/深色色阶；
 * - B：允许对主色、次色、背景、表面、文字、边框逐角色覆盖；
 * - 所有输入仅接受 #RRGGBB，校验对比度后才允许保存。
 */
object ThemeColorGenerator {
    const val PRIMARY = "primary"
    const val SECONDARY = "secondary"
    const val BACKGROUND = "background"
    const val SURFACE = "surface"
    const val TEXT = "text"
    const val BORDER = "border"

    val editableRoles: List<String> = listOf(PRIMARY, SECONDARY, BACKGROUND, SURFACE, TEXT, BORDER)

    /**
     * 容器色与「容器上的强调色文字」之间要求的最低对比度。
     * 比 WCAG 的 4.5 略高，留出取整与合成误差，避免边界色板刚好卡在线上。
     */
    private const val CONTAINER_MIN_CONTRAST = 4.75

    fun normalizeHex(value: String): String? {
        val raw = value.trim().removePrefix("#")
        if (raw.length != 6 || raw.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) {
            return null
        }
        return "#${raw.uppercase()}"
    }

    fun parseHex(value: String): Int? {
        val normalized = normalizeHex(value) ?: return null
        return runCatching { (0xFF000000L or normalized.drop(1).toLong(16)).toInt() }.getOrNull()
    }

    fun toHex(argb: Int): String = "#%06X".format(argb and 0x00FFFFFF)

    /** 返回完整 Material 3 核心角色色值，key 与 ColorScheme 角色名称一致。 */
    fun generate(palette: ThemeCustomPalette, dark: Boolean): Map<String, Int> {
        val normalizedSeed = normalizeHex(palette.seedHex) ?: "#4055B5"
        val seed = parseHex(normalizedSeed) ?: 0xFF4055B5.toInt()
        val hsl = toHsl(seed)
        val overrides = if (dark) palette.darkOverrides else palette.lightOverrides

        val autoBackground = hslColor(hsl.copy(s = 0.07, l = if (dark) 0.085 else 0.975))
        val autoSurface = hslColor(hsl.copy(s = 0.06, l = if (dark) 0.125 else 0.995))
        val background = overrides[BACKGROUND]?.let(::parseHex) ?: autoBackground
        val surface = overrides[SURFACE]?.let(::parseHex) ?: autoSurface
        val backgroundHsl = toHsl(background)
        val surfaceVariant = blend(background, surface, if (dark) 0.60 else 0.38)

        // 由当前背景生成连贯的 Material 3 中性色阶；用户覆盖背景时，表面层级同步换色相。
        fun neutral(lightness: Double): Int = hslColor(
            backgroundHsl.copy(s = max(0.035, backgroundHsl.s.coerceAtMost(0.13)), l = lightness.coerceIn(0.015, 0.995))
        )
        val backgroundL = backgroundHsl.l
        val layerLevels = if (dark) {
            listOf(
                (backgroundL - 0.030).coerceAtLeast(0.015),
                backgroundL,
                (backgroundL + 0.050).coerceAtMost(0.94),
                (backgroundL + 0.090).coerceAtMost(0.96),
                (backgroundL + 0.140).coerceAtMost(0.98)
            )
        } else {
            listOf(
                (backgroundL + 0.024).coerceAtMost(0.995),
                (backgroundL + 0.007).coerceAtMost(0.992),
                (backgroundL - 0.017).coerceAtLeast(0.035),
                (backgroundL - 0.043).coerceAtLeast(0.025),
                (backgroundL - 0.073).coerceAtLeast(0.02)
            )
        }
        val containerLowest = neutral(if (dark) layerLevels[0] else max(layerLevels[0], toHsl(surface).l))
        val containerLow = neutral(layerLevels[1])
        val container = neutral(layerLevels[2])
        val containerHigh = neutral(layerLevels[3])
        val containerHighest = neutral(layerLevels[4])
        val surfaces = listOf(
            background, surface, surfaceVariant, containerLowest, containerLow,
            container, containerHigh, containerHighest
        )

        val primaryHsl = hsl.copy(s = hsl.s.coerceIn(0.38, 0.72))
        val secondaryHsl = hsl.copy(h = (hsl.h + 34.0) % 360.0, s = hsl.s.coerceIn(0.25, 0.48))
        val tertiaryHsl = hsl.copy(h = (hsl.h + 72.0) % 360.0, s = max(0.38, hsl.s.coerceAtMost(0.62)))
        val primary = contrastSafeAccent(primaryHsl, dark, if (dark) 0.74 else 0.39, surfaces)
        val secondary = contrastSafeAccent(secondaryHsl, dark, if (dark) 0.78 else 0.37, surfaces)
        val tertiary = contrastSafeAccent(tertiaryHsl, dark, if (dark) 0.79 else 0.39, surfaces)

        val auto = linkedMapOf(
            PRIMARY to primary,
            SECONDARY to secondary,
            "tertiary" to tertiary,
            BACKGROUND to background,
            SURFACE to surface,
            "surfaceVariant" to surfaceVariant,
            "onSurface" to readableNeutralText(hsl, dark, if (dark) 0.93 else 0.135, surfaces),
            "onBackground" to readableNeutralText(hsl, dark, if (dark) 0.93 else 0.135, surfaces),
            "onSurfaceVariant" to readableNeutralText(hsl, dark, if (dark) 0.76 else 0.30, surfaces),
            "outline" to readableBorder(hsl, dark, surfaces),
            "outlineVariant" to neutral(if (dark) (backgroundL + 0.20) else (backgroundL - 0.20)),
            "surfaceTint" to primary,
            "surfaceDim" to neutral(if (dark) (backgroundL - 0.03) else (backgroundL - 0.075)),
            "surfaceBright" to neutral(if (dark) (backgroundL + 0.22) else (backgroundL + 0.02)),
            "surfaceContainerLowest" to containerLowest,
            "surfaceContainerLow" to containerLow,
            "surfaceContainer" to container,
            "surfaceContainerHigh" to containerHigh,
            "surfaceContainerHighest" to containerHighest,
            "error" to if (dark) 0xFFFFB4AB.toInt() else 0xFFB3261E.toInt(),
            "onError" to if (dark) 0xFF690005.toInt() else 0xFFFFFFFF.toInt(),
            "errorContainer" to if (dark) 0xFF93000A.toInt() else 0xFFFCE1DF.toInt(),
            "onErrorContainer" to if (dark) 0xFFFFDAD6.toInt() else 0xFF410E0B.toInt()
        )

        editableRoles.forEach { role ->
            overrides[role]?.let(::parseHex)?.let { auto[role] = it }
        }

        // 覆盖色是用户的明确选择；从这里开始只派生依赖角色，不悄悄改写手动 HEX。
        val resolvedPrimary = auto.getValue(PRIMARY)
        val resolvedSecondary = auto.getValue(SECONDARY)
        val resolvedBackground = auto.getValue(BACKGROUND)
        val resolvedSurface = auto.getValue(SURFACE)
        val resolvedText = auto[TEXT] ?: auto.getValue("onSurface")
        val resolvedBorder = auto[BORDER] ?: auto.getValue("outline")
        val resolvedSurfaceVariant = blend(resolvedBackground, resolvedSurface, if (dark) 0.60 else 0.38)
        val containerPrimary = contrastSafeContainer(resolvedBackground, resolvedPrimary, dark, if (dark) 0.48 else 0.12)
        val containerSecondary = contrastSafeContainer(resolvedBackground, resolvedSecondary, dark, if (dark) 0.44 else 0.10)
        val containerTertiary =
            contrastSafeContainer(resolvedBackground, auto.getValue("tertiary"), dark, if (dark) 0.42 else 0.10)

        auto["primaryContainer"] = containerPrimary
        auto["onPrimaryContainer"] = bestOnColor(containerPrimary)
        auto["secondaryContainer"] = containerSecondary
        auto["onSecondaryContainer"] = bestOnColor(containerSecondary)
        auto["tertiaryContainer"] = containerTertiary
        auto["onTertiaryContainer"] = bestOnColor(containerTertiary)
        auto["onPrimary"] = bestOnColor(resolvedPrimary)
        auto["onSecondary"] = bestOnColor(resolvedSecondary)
        auto["onTertiary"] = bestOnColor(auto.getValue("tertiary"))
        auto[TEXT] = resolvedText
        auto[BORDER] = resolvedBorder
        auto["onBackground"] = resolvedText
        auto["onSurface"] = resolvedText
        auto["surfaceVariant"] = resolvedSurfaceVariant
        val generatedSecondaryText = auto.getValue("onSurfaceVariant")
        auto["onSurfaceVariant"] = if (surfacesFor(resolvedBackground, resolvedSurface, resolvedSurfaceVariant, auto).all {
                contrast(generatedSecondaryText, it) >= 4.5
            }) generatedSecondaryText else resolvedText
        auto["outline"] = resolvedBorder
        auto["outlineVariant"] = blend(resolvedBorder, resolvedSurface, if (dark) 0.40 else 0.50)
        auto["surfaceTint"] = resolvedPrimary
        auto["inverseSurface"] = resolvedText
        auto["inverseOnSurface"] = resolvedSurface
        auto["inversePrimary"] = contrastSafeAccent(
            primaryHsl,
            dark = !dark,
            targetLightness = if (dark) 0.39 else 0.73,
            surfaces = listOf(resolvedText)
        )
        return auto
    }

    private fun surfacesFor(
        background: Int,
        surface: Int,
        surfaceVariant: Int,
        colors: Map<String, Int>
    ): List<Int> = listOf(
        background, surface, surfaceVariant,
        colors.getValue("surfaceContainerLowest"), colors.getValue("surfaceContainerLow"),
        colors.getValue("surfaceContainer"), colors.getValue("surfaceContainerHigh"),
        colors.getValue("surfaceContainerHighest")
    )

    /**
     * 容器色由背景与强调色混合得到，但**混出来之后仍必须让强调色在其上可读**：
     * 状态 pill 用强调色作文字、容器色作背景，若混合比例让两者过近会掉到 4.5 以下。
     * 因此从目标混合比例开始，逐步朝「背景侧」退让；若混合路径全程不达标，
     * 再以背景色相扫描明度，取满足 4.5 且最接近「强调色明度对侧」的容器色。
     */
    private fun contrastSafeContainer(
        background: Int,
        accent: Int,
        dark: Boolean,
        targetFraction: Double
    ): Int {
        var fraction = targetFraction
        while (fraction > 0.0) {
            val candidate = blend(background, accent, fraction)
            if (contrast(accent, candidate) >= CONTAINER_MIN_CONTRAST) return candidate
            fraction -= 0.02
        }
        // 混合路径全部不达标：沿背景色相扫明度，保证强调色始终有 4.5 的可读底。
        // 深色下容器要比强调色更暗、浅色下更亮，这样强调色作为前景才不会糊在容器上。
        val backgroundHsl = toHsl(background)
        val accentLightness = toHsl(accent).l
        val targetLightness =
            (accentLightness + if (dark) -0.30 else 0.30).coerceIn(0.02, 0.98)
        val scan = generateSequence(0.02) { it + 0.005 }
            .takeWhile { it <= 0.98 }
            .map { lightness ->
                hslColor(backgroundHsl.copy(s = max(0.02, backgroundHsl.s), l = lightness))
            }
            .filter { contrast(accent, it) >= CONTAINER_MIN_CONTRAST }
            .toList()
        return scan.minByOrNull { abs(toHsl(it).l - targetLightness) }
            ?: hslColor(backgroundHsl.copy(s = max(0.02, backgroundHsl.s), l = targetLightness))
    }

    private fun contrastSafeAccent(
        hsl: Hsl,
        dark: Boolean,
        targetLightness: Double,
        surfaces: List<Int>
    ): Int {
        val range = if (dark) 0.58..0.94 else 0.16..0.48
        val candidates = (0..((range.endInclusive - range.start) / 0.005).toInt()).map { index ->
            val lightness = range.start + index * 0.005
            hslColor(hsl.copy(l = lightness))
        }.filter { color -> surfaces.all { contrast(color, it) >= 4.5 } }
        return candidates.minByOrNull { abs(toHsl(it).l - targetLightness) }
            ?: hslColor(hsl.copy(l = targetLightness))
    }

    private fun readableNeutralText(
        hsl: Hsl,
        dark: Boolean,
        targetLightness: Double,
        surfaces: List<Int>
    ): Int {
        val range = if (dark) 0.72..0.99 else 0.015..0.34
        val candidates = (0..((range.endInclusive - range.start) / 0.005).toInt()).map { index ->
            hslColor(hsl.copy(s = 0.18, l = range.start + index * 0.005))
        }.filter { color -> surfaces.all { contrast(color, it) >= 4.5 } }
        return candidates.minByOrNull { abs(toHsl(it).l - targetLightness) }
            ?: hslColor(hsl.copy(s = 0.18, l = targetLightness))
    }

    private fun readableBorder(hsl: Hsl, dark: Boolean, surfaces: List<Int>): Int {
        val range = if (dark) 0.38..0.72 else 0.20..0.48
        val candidates = (0..((range.endInclusive - range.start) / 0.005).toInt()).map { index ->
            hslColor(hsl.copy(s = 0.20, l = range.start + index * 0.005))
        }.filter { color -> surfaces.all { contrast(color, it) >= 3.0 } }
        return candidates.minByOrNull { abs(toHsl(it).l - if (dark) 0.60 else 0.43) }
            ?: hslColor(hsl.copy(s = 0.20, l = if (dark) 0.60 else 0.43))
    }

    /** 手动角色需同时满足文本/控件对比度；不允许把低对比度色板保存为全局主题。 */
    fun isValid(palette: ThemeCustomPalette): Boolean {
        if (normalizeHex(palette.seedHex) == null) return false
        val allOverrides = palette.lightOverrides.values + palette.darkOverrides.values
        if (allOverrides.any { normalizeHex(it) == null }) return false
        return validateMode(palette, dark = false) && validateMode(palette, dark = true)
    }

    private fun validateMode(palette: ThemeCustomPalette, dark: Boolean): Boolean {
        val colors = generate(palette, dark)
        val surfaces = listOf(
            colors.getValue(BACKGROUND),
            colors.getValue(SURFACE),
            colors.getValue("surfaceVariant"),
            colors.getValue("surfaceContainerLowest"),
            colors.getValue("surfaceContainerLow"),
            colors.getValue("surfaceContainer"),
            colors.getValue("surfaceContainerHigh"),
            colors.getValue("surfaceContainerHighest")
        )
        val text = colors.getValue("onSurface")
        val secondaryText = colors.getValue("onSurfaceVariant")
        if (surfaces.any { contrast(text, it) < 4.5 || contrast(secondaryText, it) < 4.5 }) return false
        val accentRoles = listOf(PRIMARY, SECONDARY, "tertiary")
        if (accentRoles.any { role -> surfaces.any { contrast(colors.getValue(role), it) < 4.5 } }) return false
        val border = colors.getValue("outline")
        if (contrast(border, colors.getValue(BACKGROUND)) < 3.0) return false
        if (contrast(border, colors.getValue("surfaceContainerHigh")) < 3.0) return false

        // Success/warning/info remain semantically stable across palettes; reject backgrounds
        // that would make those fixed status colors unreadable in the actual UI.
        val semanticAccents = if (dark) {
            listOf(0xFF8BCDA8.toInt(), 0xFFE6BD76.toInt(), 0xFFC2B49F.toInt())
        } else {
            listOf(0xFF286B4B.toInt(), 0xFF82550D.toInt(), 0xFF5E5248.toInt())
        }
        val statusSurfaces = listOf(
            colors.getValue(BACKGROUND),
            colors.getValue(SURFACE),
            colors.getValue("surfaceContainerHigh")
        )
        if (semanticAccents.any { foreground -> statusSurfaces.any { contrast(foreground, it) < 4.5 } }) {
            return false
        }
        val error = colors.getValue("error")
        if (statusSurfaces.any { contrast(error, it) < 4.5 }) return false
        return true
    }

    fun contrast(argbA: Int, argbB: Int): Double {
        val a = luminance(argbA)
        val b = luminance(argbB)
        return (max(a, b) + 0.05) / (min(a, b) + 0.05)
    }

    private data class Hsl(val h: Double, val s: Double, val l: Double)

    private fun toHsl(argb: Int): Hsl {
        val r = ((argb shr 16) and 0xFF) / 255.0
        val g = ((argb shr 8) and 0xFF) / 255.0
        val b = (argb and 0xFF) / 255.0
        val maxC = max(r, max(g, b))
        val minC = min(r, min(g, b))
        val delta = maxC - minC
        val lightness = (maxC + minC) / 2.0
        val saturation = if (delta == 0.0) 0.0 else delta / (1.0 - abs(2.0 * lightness - 1.0))
        val hue = when {
            delta == 0.0 -> 0.0
            maxC == r -> 60.0 * (((g - b) / delta) % 6.0)
            maxC == g -> 60.0 * (((b - r) / delta) + 2.0)
            else -> 60.0 * (((r - g) / delta) + 4.0)
        }.let { if (it < 0.0) it + 360.0 else it }
        return Hsl(hue, saturation, lightness)
    }

    private fun hslColor(hsl: Hsl): Int {
        val c = (1.0 - abs(2.0 * hsl.l - 1.0)) * hsl.s
        val x = c * (1.0 - abs((hsl.h / 60.0) % 2.0 - 1.0))
        val m = hsl.l - c / 2.0
        val (r1, g1, b1) = when {
            hsl.h < 60.0 -> Triple(c, x, 0.0)
            hsl.h < 120.0 -> Triple(x, c, 0.0)
            hsl.h < 180.0 -> Triple(0.0, c, x)
            hsl.h < 240.0 -> Triple(0.0, x, c)
            hsl.h < 300.0 -> Triple(x, 0.0, c)
            else -> Triple(c, 0.0, x)
        }
        val r = ((r1 + m) * 255.0).toInt().coerceIn(0, 255)
        val g = ((g1 + m) * 255.0).toInt().coerceIn(0, 255)
        val b = ((b1 + m) * 255.0).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun blend(from: Int, to: Int, fraction: Double): Int {
        val t = fraction.coerceIn(0.0, 1.0)
        fun channel(shift: Int): Int {
            val a = (from shr shift) and 0xFF
            val b = (to shr shift) and 0xFF
            return (a + (b - a) * t).toInt().coerceIn(0, 255)
        }
        return (0xFF shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }

    private fun bestOnColor(background: Int): Int {
        val black = 0xFF000000.toInt()
        val white = 0xFFFFFFFF.toInt()
        return if (contrast(black, background) >= contrast(white, background)) black else white
    }

    private fun luminance(argb: Int): Double {
        fun linear(channel: Int): Double {
            val value = channel / 255.0
            // WCAG 2.x 的 sRGB 线性化是 2.4 次幂；写成 3 次幂会让本模块算出的对比度
            // 与测试/真实观感系统性偏高，导致「自己以为达标、实际不达标」。
            return if (value <= 0.04045) value / 12.92 else ((value + 0.055) / 1.055).pow(2.4)
        }
        val r = linear((argb shr 16) and 0xFF)
        val g = linear((argb shr 8) and 0xFF)
        val b = linear(argb and 0xFF)
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }
}
