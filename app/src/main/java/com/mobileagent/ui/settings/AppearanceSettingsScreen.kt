package com.mobileagent.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.NightlightRound
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.model.AppLanguage
import com.mobileagent.model.AppearanceLimits
import com.mobileagent.model.ThemeCustomPalette
import com.mobileagent.model.ThemeMode
import com.mobileagent.model.ThemePalette
import com.mobileagent.model.ThemeSettings
import com.mobileagent.ui.common.ResponsiveContentFrame
import com.mobileagent.ui.settings.components.SettingsEntry
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing
import com.mobileagent.ui.theme.ThemeColorGenerator
import kotlin.math.abs
import kotlin.math.roundToInt

/** 外观设置页（从 SettingsScreen.kt 拆出） */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppearanceScreen(
    theme: ThemeSettings,
    language: AppLanguage,
    onThemeModeChange: (ThemeMode) -> Unit,
    onPaletteChange: (ThemePalette) -> Unit,
    onCustomPaletteChange: (ThemeCustomPalette) -> Unit,
    onLanguageChange: (AppLanguage) -> Unit,
    onDynamicColorChange: (Boolean) -> Unit,
    onAmoledChange: (Boolean) -> Unit,
    onSmoothStreamChange: (Boolean) -> Unit,
    onShowModelNameChange: (Boolean) -> Unit,
    onShowTimestampChange: (Boolean) -> Unit,
    onShowMessageMetaChange: (Boolean) -> Unit,
    onShowTaskProgressChange: (Boolean) -> Unit,
    onShowUserAvatarChange: (Boolean) -> Unit,
    onBubbleOpacityChange: (Float) -> Unit,
    onChatFontScaleChange: (Float) -> Unit,
    onAutoConvertLongTextToDocChange: (Boolean) -> Unit,
    onLongTextToDocThresholdChange: (Int) -> Unit,
    onBack: () -> Unit
) {
    // 自定义配色编辑器的展开态：纯 UI 局部状态，不参与任何配置读写
    var customExpanded by remember(theme.palette) { mutableStateOf(theme.palette == ThemePalette.CUSTOM) }
    var showLanguagePicker by rememberSaveable { mutableStateOf(false) }

    if (showLanguagePicker) {
        BackHandler { showLanguagePicker = false }
        LanguagePickerScreen(
            language = language,
            onSelect = { selected ->
                showLanguagePicker = false
                if (selected != language) onLanguageChange(selected)
            },
            onBack = { showLanguagePicker = false }
        )
        return
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.appearance_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                }
            )
        }
    ) { padding ->
        ResponsiveContentFrame(modifier = Modifier.fillMaxSize().padding(padding)) {
            Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
        ) {
            V2Group(title = stringResource(R.string.appearance_group_theme)) {
                // 主题模式三选一：分段卡片，索引顺序与 ThemeMode.entries 保持一致
                val themeLabels = listOf(
                    stringResource(R.string.appearance_theme_system),
                    stringResource(R.string.appearance_theme_light),
                    stringResource(R.string.appearance_theme_dark)
                )
                val selectedTheme = when (theme.mode) {
                    ThemeMode.SYSTEM -> 0
                    ThemeMode.LIGHT -> 1
                    ThemeMode.DARK -> 2
                }
                V2Segmented(
                    options = themeLabels,
                    selectedIndex = selectedTheme,
                    onSelect = { index -> onThemeModeChange(ThemeMode.entries[index]) }
                )
                SwitchRow(
                    icon = Icons.Default.DarkMode,
                    title = stringResource(R.string.appearance_dynamic_color),
                    subtitle = stringResource(R.string.appearance_dynamic_color_desc),
                    checked = theme.dynamicColor,
                    onToggle = onDynamicColorChange
                )
                val isLightMode = theme.mode == ThemeMode.LIGHT
                if (isLightMode) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = Spacing.page)
                            .padding(top = Spacing.xs),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        StatusBadge(
                            text = stringResource(R.string.appearance_amoled_dark_only),
                            accent = false
                        )
                    }
                }
                Column(modifier = Modifier.alpha(if (isLightMode) 0.72f else 1f)) {
                    SwitchRow(
                        icon = Icons.Default.NightlightRound,
                        title = stringResource(R.string.appearance_amoled),
                        subtitle = stringResource(R.string.appearance_amoled_desc),
                        checked = theme.amoled,
                        onToggle = onAmoledChange
                    )
                }
                SwitchRow(
                    icon = Icons.Default.Edit,
                    title = stringResource(R.string.appearance_smooth_stream),
                    subtitle = stringResource(R.string.appearance_smooth_stream_desc),
                    checked = theme.smoothStream,
                    onToggle = onSmoothStreamChange
                )
            }

            V2Group(title = stringResource(R.string.appearance_palette_group)) {
                Text(
                    text = stringResource(R.string.appearance_palette_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = Spacing.page, vertical = Spacing.xs)
                )
                PalettePicker(
                    selected = theme.palette,
                    customPalette = theme.customPalette,
                    onSelect = onPaletteChange
                )
                if (theme.palette == ThemePalette.CUSTOM) {
                    // 自定义配色编辑器收进折叠区，展开态只影响显示
                    V2ClickableRow(
                        title = stringResource(R.string.appearance_custom_title),
                        subtitle = stringResource(R.string.appearance_custom_desc),
                        onClick = { customExpanded = !customExpanded }
                    )
                    if (customExpanded) {
                        CustomPaletteEditor(
                            palette = theme.customPalette,
                            onApply = onCustomPaletteChange
                        )
                    }
                }
            }

            V2Group(title = stringResource(R.string.appearance_group_language)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .clickable(role = Role.Button) { showLanguagePicker = true }
                        .padding(horizontal = Spacing.page, vertical = Spacing.md)
                ) {
                    Text(
                        text = stringResource(R.string.appearance_group_language),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = stringResource(languageLabel(language)),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(end = Spacing.xs)
                    )
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            V2Group(title = stringResource(R.string.appearance_preview_group)) {
                ChatAppearanceLivePreview(theme = theme)
            }

            V2Group(title = stringResource(R.string.appearance_group_message)) {
                SwitchRow(
                    icon = Icons.Default.Memory,
                    title = stringResource(R.string.appearance_show_model),
                    subtitle = stringResource(R.string.appearance_show_model_desc),
                    checked = theme.showModelName,
                    onToggle = onShowModelNameChange
                )
                SwitchRow(
                    icon = Icons.Default.Schedule,
                    title = stringResource(R.string.appearance_show_time),
                    subtitle = stringResource(R.string.appearance_show_time_desc),
                    checked = theme.showTimestamp,
                    onToggle = onShowTimestampChange
                )
                SwitchRow(
                    icon = Icons.Default.Memory,
                    title = stringResource(R.string.appearance_show_meta),
                    subtitle = stringResource(R.string.appearance_show_meta_desc),
                    checked = theme.showMessageMeta,
                    onToggle = onShowMessageMetaChange
                )
                SwitchRow(
                    icon = Icons.Default.Person,
                    title = stringResource(R.string.appearance_show_avatar),
                    subtitle = stringResource(R.string.appearance_show_avatar_desc),
                    checked = theme.showUserAvatar,
                    onToggle = onShowUserAvatarChange
                )
                SwitchRow(
                    icon = Icons.Default.Checklist,
                    title = stringResource(R.string.appearance_show_task_progress),
                    subtitle = stringResource(R.string.appearance_show_task_progress_desc),
                    checked = theme.showTaskProgress,
                    onToggle = onShowTaskProgressChange
                )
                SwitchRow(
                    icon = Icons.Default.Description,
                    title = stringResource(R.string.appearance_auto_convert_long_text),
                    subtitle = stringResource(R.string.appearance_auto_convert_long_text_desc),
                    checked = theme.autoConvertLongTextToDoc,
                    onToggle = onAutoConvertLongTextToDocChange
                )
                if (theme.autoConvertLongTextToDoc) {
                    SliderRow(
                        title = stringResource(R.string.appearance_long_text_threshold),
                        subtitle = stringResource(R.string.appearance_long_text_threshold_desc),
                        value = theme.longTextToDocThreshold.toFloat(),
                        range = AppearanceLimits.MIN_LONG_TEXT_TO_DOC_THRESHOLD.toFloat()..AppearanceLimits.MAX_LONG_TEXT_TO_DOC_THRESHOLD.toFloat(),
                        steps = ((AppearanceLimits.MAX_LONG_TEXT_TO_DOC_THRESHOLD - AppearanceLimits.MIN_LONG_TEXT_TO_DOC_THRESHOLD) / AppearanceLimits.LONG_TEXT_TO_DOC_STEP) - 1,
                        onValueChange = { onLongTextToDocThresholdChange(it.roundToInt()) },
                        valueLabel = { current ->
                            stringResource(
                                R.string.appearance_long_text_threshold_value,
                                AppearanceLimits.clampLongTextToDocThreshold(current.roundToInt())
                            )
                        }
                    )
                }
                SliderRow(
                    title = stringResource(R.string.appearance_bubble_opacity),
                    subtitle = stringResource(R.string.appearance_bubble_opacity_desc),
                    value = theme.bubbleOpacity,
                    range = AppearanceLimits.MIN_BUBBLE_OPACITY..AppearanceLimits.MAX_BUBBLE_OPACITY,
                    onValueChange = onBubbleOpacityChange,
                    defaultValue = 1.0f
                )
            }

            V2Group(title = stringResource(R.string.appearance_group_font)) {
                SliderRow(
                    title = stringResource(R.string.appearance_font_scale),
                    subtitle = stringResource(R.string.appearance_font_scale_desc),
                    value = theme.chatFontScale,
                    range = AppearanceLimits.MIN_CHAT_FONT_SCALE..AppearanceLimits.MAX_CHAT_FONT_SCALE,
                    onValueChange = onChatFontScaleChange,
                    defaultValue = 1.0f
                )
            }
        }
        }
    }
}

@Composable
private fun PalettePicker(
    selected: ThemePalette,
    customPalette: ThemeCustomPalette,
    onSelect: (ThemePalette) -> Unit
) {
    val customPreview = remember(customPalette) {
        ThemeColorGenerator.generate(customPalette, dark = false)
    }
    Column(
        modifier = Modifier.fillMaxWidth().selectableGroup().padding(horizontal = Spacing.page, vertical = Spacing.sm),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        ThemePalette.entries.chunked(2).forEach { pair ->
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm), modifier = Modifier.fillMaxWidth()) {
                pair.forEach { palette ->
                    val chosen = selected == palette
                    Surface(
                        modifier = Modifier.weight(1f).selectable(
                            selected = chosen,
                            role = androidx.compose.ui.semantics.Role.RadioButton,
                            onClick = { onSelect(palette) }
                        ),
                        shape = RoundedCornerShape(Radius.md),
                        color = if (chosen) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                        border = BorderStroke(
                            if (chosen) 2.dp else 1.dp,
                            if (chosen) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)
                        )
                    ) {
                        Column(modifier = Modifier.padding(Spacing.md), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                            Text(
                                text = stringResource(palette.labelRes),
                                style = MaterialTheme.typography.labelLarge,
                                color = if (chosen) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                val swatches = if (palette == ThemePalette.CUSTOM) {
                                    listOf(
                                        Color(customPreview.getValue(ThemeColorGenerator.PRIMARY)),
                                        Color(customPreview.getValue(ThemeColorGenerator.SURFACE)),
                                        Color(customPreview.getValue("onSurface"))
                                    )
                                } else palette.previewColors
                                swatches.forEach { swatch ->
                                    Box(
                                        modifier = Modifier.size(18.dp).background(swatch, RoundedCornerShape(Radius.sm))
                                    )
                                }
                                Spacer(modifier = Modifier.weight(1f))
                                if (chosen) Icon(
                                    imageVector = Icons.Default.Check,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
                if (pair.size == 1) Spacer(modifier = Modifier.weight(1f))
            }
        }
    }
}

private val ThemePalette.labelRes: Int
    get() = when (this) {
        ThemePalette.PAPER -> R.string.appearance_palette_paper
        ThemePalette.GRAPHITE -> R.string.appearance_palette_graphite
        ThemePalette.BAY -> R.string.appearance_palette_bay
        ThemePalette.MIST -> R.string.appearance_palette_mist
        ThemePalette.MOSS -> R.string.appearance_palette_moss
        ThemePalette.CUSTOM -> R.string.appearance_palette_custom
    }

private val ThemePalette.previewColors: List<Color>
    get() = when (this) {
        ThemePalette.PAPER -> listOf(Color(0xFF8A452A), Color(0xFFE9DED1), Color(0xFF2B211B))
        ThemePalette.GRAPHITE -> listOf(Color(0xFF34566F), Color(0xFFE0E8EC), Color(0xFF1C2931))
        ThemePalette.BAY -> listOf(Color(0xFF28685F), Color(0xFFE0ECE7), Color(0xFF1B2D28))
        ThemePalette.MIST -> listOf(Color(0xFF66518A), Color(0xFFECE5F1), Color(0xFF292333))
        ThemePalette.MOSS -> listOf(Color(0xFF4A6336), Color(0xFFE7EDDC), Color(0xFF293124))
        ThemePalette.CUSTOM -> listOf(Color(0xFF4055B5), Color(0xFFE2E7FF), Color(0xFF202535))
    }


/** B+C 配色编辑器：主色种子自动生成完整色阶，浅色/深色可再逐角色覆盖。 */
@Composable
private fun CustomPaletteEditor(
    palette: ThemeCustomPalette,
    onApply: (ThemeCustomPalette) -> Unit
) {
    var seedDraft by remember(palette.seedHex) { mutableStateOf(palette.seedHex) }
    var lightDraft by remember(palette.lightOverrides) { mutableStateOf(palette.lightOverrides) }
    var darkDraft by remember(palette.darkOverrides) { mutableStateOf(palette.darkOverrides) }
    var editDark by rememberSaveable { mutableStateOf(false) }

    val normalizedSeed = ThemeColorGenerator.normalizeHex(seedDraft)
    val editingOverrides = if (editDark) darkDraft else lightDraft
    val previewPalette = ThemeCustomPalette(
        seedHex = normalizedSeed ?: palette.seedHex,
        lightOverrides = lightDraft,
        darkOverrides = darkDraft
    )
    val generated = remember(previewPalette, editDark) {
        ThemeColorGenerator.generate(previewPalette, dark = editDark)
    }
    val roles = remember {
        listOf(
            ThemeColorGenerator.PRIMARY to R.string.appearance_custom_role_primary,
            ThemeColorGenerator.SECONDARY to R.string.appearance_custom_role_secondary,
            ThemeColorGenerator.BACKGROUND to R.string.appearance_custom_role_background,
            ThemeColorGenerator.SURFACE to R.string.appearance_custom_role_surface,
            ThemeColorGenerator.TEXT to R.string.appearance_custom_role_text,
            ThemeColorGenerator.BORDER to R.string.appearance_custom_role_border
        )
    }
    val nextPalette = ThemeCustomPalette(
        seedHex = normalizedSeed ?: seedDraft,
        lightOverrides = lightDraft,
        darkOverrides = darkDraft
    )
    val hasInvalidHex = remember(normalizedSeed, lightDraft, darkDraft) {
        normalizedSeed == null || (lightDraft.values + darkDraft.values).any {
            ThemeColorGenerator.normalizeHex(it) == null
        }
    }
    val validPalette = remember(hasInvalidHex, nextPalette) {
        !hasInvalidHex && ThemeColorGenerator.isValid(nextPalette)
    }

    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.page, vertical = Spacing.sm),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            text = stringResource(R.string.appearance_custom_title),
            style = MaterialTheme.typography.titleSmall
        )
        Text(
            text = stringResource(R.string.appearance_custom_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        OutlinedTextField(
            value = seedDraft,
            onValueChange = { seedDraft = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text(stringResource(R.string.appearance_custom_seed)) },
            placeholder = { Text("#4055B5") },
            isError = normalizedSeed == null,
            supportingText = {
                if (normalizedSeed == null) Text(stringResource(R.string.appearance_custom_hex_error))
                else Text(stringResource(R.string.appearance_custom_seed_hint))
            },
            trailingIcon = {
                val color = ThemeColorGenerator.parseHex(seedDraft)?.let { Color(it) }
                if (color != null) {
                    Box(Modifier.size(26.dp).background(color, RoundedCornerShape(Radius.sm)))
                }
            }
        )
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            FilterChip(
                selected = !editDark,
                onClick = { editDark = false },
                label = { Text(stringResource(R.string.appearance_custom_light)) }
            )
            FilterChip(
                selected = editDark,
                onClick = { editDark = true },
                label = { Text(stringResource(R.string.appearance_custom_dark)) }
            )
        }
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = Color(generated.getValue(ThemeColorGenerator.BACKGROUND)),
            shape = RoundedCornerShape(Radius.md),
            border = BorderStroke(1.dp, Color(generated.getValue(ThemeColorGenerator.BORDER)))
        ) {
            Column(
                modifier = Modifier.padding(Spacing.md),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                Text(
                    text = stringResource(R.string.appearance_custom_preview),
                    style = MaterialTheme.typography.labelMedium,
                    color = Color(generated.getValue("onSurface"))
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        color = Color(generated.getValue(ThemeColorGenerator.PRIMARY)),
                        contentColor = Color(generated.getValue("onPrimary")),
                        shape = RoundedCornerShape(Radius.sm)
                    ) {
                        Text(
                            text = stringResource(R.string.appearance_custom_role_primary),
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                    Surface(
                        color = Color(generated.getValue(ThemeColorGenerator.SURFACE)),
                        contentColor = Color(generated.getValue("onSurface")),
                        shape = RoundedCornerShape(Radius.sm),
                        border = BorderStroke(1.dp, Color(generated.getValue(ThemeColorGenerator.BORDER)))
                    ) {
                        Text(
                            text = stringResource(R.string.appearance_custom_role_surface),
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                    Text(
                        text = "Aa",
                        style = MaterialTheme.typography.titleMedium,
                        color = Color(generated.getValue(ThemeColorGenerator.TEXT))
                    )
                }
            }
        }
        roles.forEach { (role, labelRes) ->
            val generatedHex = generated[role]?.let(ThemeColorGenerator::toHex).orEmpty()
            val value = editingOverrides[role].orEmpty()
            val parsed = ThemeColorGenerator.parseHex(value.ifBlank { generatedHex })
            OutlinedTextField(
                value = value,
                onValueChange = { next ->
                    val updated = if (editDark) darkDraft else lightDraft
                    val changed = if (next.isBlank()) updated - role else updated + (role to next)
                    if (editDark) darkDraft = changed else lightDraft = changed
                },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text(stringResource(labelRes)) },
                placeholder = { Text(generatedHex) },
                isError = value.isNotBlank() && ThemeColorGenerator.normalizeHex(value) == null,
                supportingText = if (value.isNotBlank() && ThemeColorGenerator.normalizeHex(value) == null) {
                    { Text(stringResource(R.string.appearance_custom_hex_error)) }
                } else null,
                trailingIcon = {
                    if (parsed != null) {
                        Box(Modifier.size(26.dp).background(Color(parsed), RoundedCornerShape(Radius.sm)))
                    }
                }
            )
        }
        if (hasInvalidHex) {
            Text(
                text = stringResource(R.string.appearance_custom_hex_error),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        } else if (!validPalette) {
            Text(
                text = stringResource(R.string.appearance_custom_contrast_error),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(
                onClick = { lightDraft = emptyMap(); darkDraft = emptyMap() },
                modifier = Modifier.weight(1f)
            ) {
                Text(stringResource(R.string.appearance_custom_reset))
            }
            Button(
                onClick = { onApply(nextPalette.copy(seedHex = normalizedSeed!!)) },
                enabled = validPalette,
                modifier = Modifier.weight(1f)
            ) {
                Text(stringResource(R.string.appearance_custom_apply))
            }
        }
    }
}

/** 右侧带开关的设置行（用 SettingsEntry，它要求 Column 作用域）。 */
@Composable
internal fun ColumnScope.SwitchRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    onToggle: (Boolean) -> Unit
) {
    SettingsEntry(
        icon = icon,
        title = title,
        subtitle = subtitle,
        trailing = { Switch(checked = checked, onCheckedChange = onToggle) },
        onClick = { onToggle(!checked) }
    )
}

/** 带百分比读数的滑块行。 */
@Composable
internal fun SliderRow(
    title: String,
    subtitle: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit,
    steps: Int = 0,
    defaultValue: Float? = null,
    valueLabel: @Composable (Float) -> String = { AppearanceLimits.percent(it) }
) {
    // 拖动时只改本地 state，松手才落库：逐帧写 DataStore 会触发全应用重组 + 写盘风暴
    var draft by remember(value) { mutableFloatStateOf(value) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.page, vertical = Spacing.sm)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyLarge)
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (defaultValue != null && abs(draft - defaultValue) > 0.005f) {
                TextButton(
                    onClick = {
                        draft = defaultValue
                        onValueChange(defaultValue)
                    }
                ) {
                    Text(
                        text = stringResource(R.string.appearance_slider_reset),
                        style = MaterialTheme.typography.labelMedium
                    )
                }
            }
            Text(
                text = valueLabel(draft),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary
            )
        }
        Slider(
            value = draft,
            onValueChange = { draft = it },
            onValueChangeFinished = { onValueChange(draft) },
            valueRange = range,
            steps = steps
        )
    }
}



/** 系统设置风格的全屏语言选择页：圆角卡片内竖排选项 + 右侧对勾。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LanguagePickerScreen(
    language: AppLanguage,
    onSelect: (AppLanguage) -> Unit,
    onBack: () -> Unit
) {
    val options = listOf(
        Triple(AppLanguage.SYSTEM, R.string.appearance_language_system, "System default"),
        Triple(AppLanguage.ZH, R.string.appearance_language_zh, "Chinese (Simplified)"),
        Triple(AppLanguage.EN, R.string.appearance_language_en, "英文")
    )
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.appearance_group_language)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.common_back)
                        )
                    }
                }
            )
        }
    ) { padding ->
        ResponsiveContentFrame(modifier = Modifier.fillMaxSize().padding(padding)) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = Spacing.page, vertical = Spacing.sm)
            ) {
                Text(
                    text = stringResource(R.string.appearance_language_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = Spacing.xs, vertical = Spacing.sm)
                )
                Surface(
                    shape = RoundedCornerShape(Radius.lg),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.selectableGroup()) {
                        options.forEachIndexed { index, (item, labelRes, subtitle) ->
                            val selected = language == item
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 64.dp)
                                    .selectable(selected = selected, role = Role.RadioButton) {
                                        onSelect(item)
                                    }
                                    .padding(horizontal = Spacing.page, vertical = Spacing.md)
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = stringResource(labelRes),
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Text(
                                        text = subtitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(top = 2.dp)
                                    )
                                }
                                if (selected) {
                                    Icon(
                                        imageVector = Icons.Default.Check,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                            if (index < options.lastIndex) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(horizontal = Spacing.page),
                                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChatAppearanceLivePreview(theme: ThemeSettings) {
    val scaledSp = (14f * theme.chatFontScale).sp
    val scaledLineHeight = (20f * theme.chatFontScale).sp
    val bubbleAlpha = theme.bubbleOpacity.coerceIn(
        AppearanceLimits.MIN_BUBBLE_OPACITY,
        AppearanceLimits.MAX_BUBBLE_OPACITY
    )
    Surface(
        shape = RoundedCornerShape(Radius.md),
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.page, vertical = Spacing.sm)
    ) {
        Column(
            modifier = Modifier.padding(Spacing.md),
            verticalArrangement = Arrangement.spacedBy(Spacing.md)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.Bottom
            ) {
                Surface(
                    shape = RoundedCornerShape(
                        topStart = Radius.lg,
                        topEnd = Radius.lg,
                        bottomStart = Radius.lg,
                        bottomEnd = Radius.sm
                    ),
                    color = MaterialTheme.colorScheme.primary.copy(alpha = bubbleAlpha),
                    modifier = Modifier.weight(1f, fill = false)
                ) {
                    Text(
                        text = stringResource(R.string.appearance_preview_user_msg),
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontSize = scaledSp,
                            lineHeight = scaledLineHeight
                        ),
                        color = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm)
                    )
                }
                if (theme.showUserAvatar) {
                    Spacer(Modifier.size(Spacing.xs))
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.primaryContainer,
                        modifier = Modifier.size(26.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Default.Person,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (theme.showModelName || theme.showTimestamp) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (theme.showModelName) {
                            Text(
                                text = stringResource(R.string.appearance_preview_model_name),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        if (theme.showTimestamp) {
                            Text(
                                text = "06:18",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
                Surface(
                    shape = RoundedCornerShape(
                        topStart = Radius.sm,
                        topEnd = Radius.lg,
                        bottomStart = Radius.lg,
                        bottomEnd = Radius.lg
                    ),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = bubbleAlpha),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = stringResource(R.string.appearance_preview_ai_msg),
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontSize = scaledSp,
                            lineHeight = scaledLineHeight
                        ),
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm)
                    )
                }
                if (theme.showMessageMeta) {
                    Text(
                        text = stringResource(R.string.appearance_preview_meta),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}
