package com.mobileagent.ui.chat.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import com.mobileagent.R
import com.mobileagent.model.ModelOption
import com.mobileagent.model.PerfMode
import com.mobileagent.model.ThinkingLevel
import com.mobileagent.model.ToolTransportPreference
import com.mobileagent.model.formatModelRef
import androidx.compose.ui.unit.dp
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing

/** 设置菜单的二级页；二级页复用同一个 popup，避免两个 Popup 同时请求焦点。 */
internal enum class ComposerSettingsPage { Root, Transport, PerfMode, Image, Video }

/** 一级菜单行右侧的尾部图标。 */
private enum class ComposerMenuTrailing { Check, Chevron, ExpandCollapsed, ExpandExpanded }

/** 设置入口在紧凑态和展开态共用，避免紧凑态点击后没有菜单承载节点。 */
@Composable
internal fun ComposerSettingsAction(
    contentDescription: String,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    searchEnabled: Boolean,
    toolTransportPreference: ToolTransportPreference,
    thinkingLevel: ThinkingLevel,
    onToggleSearch: () -> Unit,
    onToolTransportPreferenceChange: (ToolTransportPreference) -> Unit,
    onOpenThinkingPicker: () -> Unit,
    perfMode: PerfMode,
    onPerfModeChange: (PerfMode) -> Unit,
    /** 会话级图像模型覆盖的存储串；null = 继承全局。 */
    imageModelOverride: String? = null,
    /** 一级「图像模型」右侧展示值（调用方已渲染好）。 */
    imageModelLabel: String = "",
    /** 会话级图像模型候选（同一份 availableModels，不额外取数）。 */
    imageModelOptions: List<ModelOption> = emptyList(),
    onSetImageModel: (String) -> Unit = {},
    onClearImageModelOverride: () -> Unit = {},
    videoModelOverride: String? = null,
    videoModelLabel: String = "",
    onSetVideoModel: (String) -> Unit = {},
    onClearVideoModelOverride: () -> Unit = {},
    compact: Boolean = false,
    page: ComposerSettingsPage = ComposerSettingsPage.Root,
    onPageChange: (ComposerSettingsPage) -> Unit = {},
    visualGenExpanded: Boolean = false,
    onVisualGenExpandedChange: (Boolean) -> Unit = {}
) {
    // 一级只留 5 个入口：原先 9 项（其中 6 个双行项）平铺会把菜单撑到约 530dp、占掉大半屏。
    // 通道、节奏与图像模型的细项下沉到同一 popup 内的二级页，用顶部返回行回到一级。
    Box {
        // 设置入口保持中性外观；具体启用状态仅在菜单选项内部显示。
        CircleAction(
            icon = Icons.Default.Tune,
            contentDescription = contentDescription,
            onClick = {
                onPageChange(ComposerSettingsPage.Root)
                onVisualGenExpandedChange(false)
                onExpandedChange(true)
            },
            compact = compact
        )
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { onExpandedChange(false) }
        ) {
            when (page) {
                ComposerSettingsPage.Root -> {
                    val hasVisualOverride = imageModelOverride != null || videoModelOverride != null
                    ComposerStatusSummaryBar(
                        searchEnabled = searchEnabled,
                        thinkingLevel = thinkingLevel,
                        perfMode = perfMode,
                        hasVisualOverride = hasVisualOverride
                    )
                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                    ComposerMenuEntry(
                        icon = Icons.Default.Public,
                        title = stringResource(R.string.composer_search_option),
                        value = stringResource(
                            if (searchEnabled) R.string.composer_option_on else R.string.composer_option_off
                        ),
                        valueHighlighted = searchEnabled,
                        trailing = if (searchEnabled) ComposerMenuTrailing.Check else null,
                        onClick = {
                            // 保持菜单展开，便于继续调整联网工具通道或其他会话设置。
                            onToggleSearch()
                        }
                    )
                    // 通道只在联网开启时有意义，与旧版「关闭搜索即隐藏该分组」保持一致。
                    if (searchEnabled) {
                        ComposerMenuEntry(
                            icon = Icons.Default.SwapHoriz,
                            title = stringResource(R.string.composer_search_transport_title),
                            value = stringResource(toolTransportPreference.titleRes),
                            valueHighlighted = toolTransportPreference != ToolTransportPreference.AUTO,
                            trailing = ComposerMenuTrailing.Chevron,
                            onClick = { onPageChange(ComposerSettingsPage.Transport) }
                        )
                    }
                    ComposerMenuEntry(
                        icon = Icons.Default.Psychology,
                        title = stringResource(R.string.thinking_picker_title),
                        value = stringResource(thinkingLevel.labelRes),
                        valueHighlighted = thinkingLevel != ThinkingLevel.AUTO,
                        onClick = {
                            onExpandedChange(false)
                            onOpenThinkingPicker()
                        }
                    )
                    // 图像模型只有二态：继承全局 / 本会话指定一个（无「禁用」语义）。
                    ComposerMenuEntry(
                        icon = Icons.Default.Image,
                        title = stringResource(R.string.visual_gen_models),
                        value = if (hasVisualOverride) {
                            listOfNotNull(
                                imageModelOverride?.let { imageModelLabel },
                                videoModelOverride?.let { videoModelLabel }
                            ).joinToString(" · ")
                        } else {
                            stringResource(R.string.image_model_follow_global)
                        },
                        valueHighlighted = hasVisualOverride,
                        trailing = if (visualGenExpanded) {
                            ComposerMenuTrailing.ExpandExpanded
                        } else {
                            ComposerMenuTrailing.ExpandCollapsed
                        },
                        onClick = { onVisualGenExpandedChange(!visualGenExpanded) }
                    )
                    if (visualGenExpanded) {
                        ComposerMenuEntry(
                            icon = Icons.Default.Image,
                            title = stringResource(R.string.role_image),
                            value = imageModelLabel.ifBlank {
                                stringResource(R.string.image_model_follow_global)
                            },
                            valueHighlighted = imageModelOverride != null,
                            trailing = ComposerMenuTrailing.Chevron,
                            indented = true,
                            onClick = { onPageChange(ComposerSettingsPage.Image) }
                        )
                        ComposerMenuEntry(
                            icon = Icons.Default.PlayArrow,
                            title = stringResource(R.string.role_video),
                            value = videoModelLabel.ifBlank {
                                stringResource(R.string.video_model_follow_global)
                            },
                            valueHighlighted = videoModelOverride != null,
                            trailing = ComposerMenuTrailing.Chevron,
                            indented = true,
                            onClick = { onPageChange(ComposerSettingsPage.Video) }
                        )
                    }
                    ComposerMenuEntry(
                        icon = Icons.Filled.Speed,
                        title = stringResource(R.string.perfmode_picker_title),
                        value = stringResource(perfMode.titleRes),
                        valueHighlighted = perfMode != PerfMode.FAST,
                        trailing = ComposerMenuTrailing.Chevron,
                        onClick = { onPageChange(ComposerSettingsPage.PerfMode) }
                    )
                }

                ComposerSettingsPage.Transport -> {
                    ComposerMenuBackRow(
                        title = stringResource(R.string.composer_search_transport_title),
                        onClick = { onPageChange(ComposerSettingsPage.Root) }
                    )
                    ToolTransportPreference.entries.forEach { preference ->
                        ComposerMenuChoiceRow(
                            title = stringResource(preference.titleRes),
                            desc = stringResource(preference.descRes),
                            selected = toolTransportPreference == preference,
                            onClick = {
                                onToolTransportPreferenceChange(preference)
                                onExpandedChange(false)
                            }
                        )
                    }
                }

                ComposerSettingsPage.PerfMode -> {
                    ComposerMenuBackRow(
                        title = stringResource(R.string.perfmode_picker_title),
                        onClick = { onPageChange(ComposerSettingsPage.Root) }
                    )
                    PerfMode.entries.forEach { mode ->
                        ComposerMenuChoiceRow(
                            title = stringResource(mode.titleRes),
                            desc = stringResource(mode.descRes),
                            selected = perfMode == mode,
                            onClick = {
                                onPerfModeChange(mode)
                                onExpandedChange(false)
                            }
                        )
                    }
                }

                ComposerSettingsPage.Image -> {
                    ComposerMenuBackRow(
                        title = stringResource(R.string.role_image),
                        onClick = { onPageChange(ComposerSettingsPage.Root) }
                    )
                    ComposerMenuChoiceRow(
                        title = stringResource(R.string.image_model_follow_global),
                        desc = stringResource(R.string.image_model_follow_global_desc),
                        selected = imageModelOverride == null,
                        onClick = {
                            onClearImageModelOverride()
                            onExpandedChange(false)
                        }
                    )
                    ComposerMenuNoteRow(stringResource(R.string.image_model_picker_hint))
                    if (imageModelOptions.isEmpty()) {
                        ComposerMenuNoteRow(stringResource(R.string.model_picker_empty))
                    }
                    // 旧覆盖可能是纯模型名（无 `provider@` 前缀）：没有任何候选能整串匹配时
                    // 退化成按模型名匹配，避免「明明覆盖着却一行都不打勾」。
                    val qualifiedMatch = imageModelOverride != null &&
                        imageModelOptions.any {
                            formatModelRef(it.providerId, it.model) == imageModelOverride
                        }
                    imageModelOptions.forEach { option ->
                        val stored = formatModelRef(option.providerId, option.model)
                        ComposerMenuChoiceRow(
                            title = option.model,
                            desc = option.providerName,
                            selected = if (qualifiedMatch) {
                                stored == imageModelOverride
                            } else {
                                imageModelOverride != null && option.model == imageModelOverride
                            },
                            onClick = {
                                onSetImageModel(stored)
                                onExpandedChange(false)
                            }
                        )
                    }
                }

                ComposerSettingsPage.Video -> {
                    ComposerMenuBackRow(
                        title = stringResource(R.string.role_video),
                        onClick = { onPageChange(ComposerSettingsPage.Root) }
                    )
                    ComposerMenuChoiceRow(
                        title = stringResource(R.string.video_model_follow_global),
                        desc = stringResource(R.string.video_model_follow_global_desc),
                        selected = videoModelOverride == null,
                        onClick = {
                            onClearVideoModelOverride()
                            onExpandedChange(false)
                        }
                    )
                    ComposerMenuNoteRow(stringResource(R.string.video_model_picker_hint))
                    if (imageModelOptions.isEmpty()) {
                        ComposerMenuNoteRow(stringResource(R.string.model_picker_empty))
                    }
                    val qualifiedMatch = videoModelOverride != null &&
                        imageModelOptions.any {
                            formatModelRef(it.providerId, it.model) == videoModelOverride
                        }
                    imageModelOptions.forEach { option ->
                        val stored = formatModelRef(option.providerId, option.model)
                        ComposerMenuChoiceRow(
                            title = option.model,
                            desc = option.providerName,
                            selected = if (qualifiedMatch) {
                                stored == videoModelOverride
                            } else {
                                videoModelOverride != null && option.model == videoModelOverride
                            },
                            onClick = {
                                onSetVideoModel(stored)
                                onExpandedChange(false)
                            }
                        )
                    }
                }
            }
        }
    }
}

/** 一级菜单顶部状态摘要条：以语义胶囊一眼展示当前生效的会话覆盖项。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ComposerStatusSummaryBar(
    searchEnabled: Boolean,
    thinkingLevel: ThinkingLevel,
    perfMode: PerfMode,
    hasVisualOverride: Boolean
) {
    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.md, vertical = Spacing.xs),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        ComposerStatusPill(
            text = if (searchEnabled) {
                stringResource(R.string.composer_status_search)
            } else {
                "${stringResource(R.string.composer_search_option)}: ${stringResource(R.string.composer_option_off)}"
            },
            active = searchEnabled
        )
        ComposerStatusPill(
            text = stringResource(R.string.composer_status_thinking, stringResource(thinkingLevel.labelRes)),
            active = thinkingLevel != ThinkingLevel.AUTO
        )
        ComposerStatusPill(
            text = stringResource(R.string.composer_status_perf, stringResource(perfMode.titleRes)),
            active = perfMode != PerfMode.FAST
        )
        if (hasVisualOverride) {
            ComposerStatusPill(
                text = stringResource(R.string.composer_status_visual_override),
                active = true
            )
        }
    }
}

@Composable
private fun ComposerStatusPill(text: String, active: Boolean) {
    Surface(
        shape = RoundedCornerShape(Radius.sm),
        color = if (active) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)
        }
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = if (active) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
        )
    }
}

/** 一级菜单行：图标 + 标题 + 右侧当前值，可带勾选或进入二级的箭头。 */
@Composable
private fun ComposerMenuEntry(
    icon: ImageVector,
    title: String,
    value: String,
    valueHighlighted: Boolean = false,
    trailing: ComposerMenuTrailing? = null,
    indented: Boolean = false,
    onClick: () -> Unit
) {
    DropdownMenuItem(
        modifier = if (indented) Modifier.padding(start = Spacing.lg) else Modifier,
        text = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = title,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                Spacer(Modifier.width(Spacing.sm))
                if (valueHighlighted) {
                    Surface(
                        shape = RoundedCornerShape(Radius.sm),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.75f)
                    ) {
                        Text(
                            text = value,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                } else {
                    Text(
                        text = value,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        },
        leadingIcon = { Icon(imageVector = icon, contentDescription = null) },
        trailingIcon = when (trailing) {
            ComposerMenuTrailing.Check -> {
                { Icon(Icons.Default.Check, contentDescription = null) }
            }

            ComposerMenuTrailing.Chevron -> {
                { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null) }
            }

            ComposerMenuTrailing.ExpandCollapsed -> {
                { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null) }
            }

            ComposerMenuTrailing.ExpandExpanded -> {
                {
                    Icon(
                        Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = null,
                        modifier = Modifier.rotate(90f)
                    )
                }
            }

            null -> null
        },
        onClick = onClick
    )
}

/** 二级页顶部的返回行，标题就是当前分组名。 */
@Composable
private fun ComposerMenuBackRow(title: String, onClick: () -> Unit) {
    DropdownMenuItem(
        text = { Text(text = title, style = MaterialTheme.typography.titleSmall) },
        leadingIcon = {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = stringResource(R.string.common_back)
            )
        },
        onClick = onClick
    )
}

/** 二级页选项：标题 + 说明，选中项打勾。 */
@Composable
private fun ComposerMenuChoiceRow(
    title: String,
    desc: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    DropdownMenuItem(
        text = {
            Column {
                Text(text = title)
                Text(
                    text = desc,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        trailingIcon = if (selected) {
            { Icon(Icons.Default.Check, contentDescription = null) }
        } else null,
        onClick = onClick
    )
}

/** 二级页的说明行：纯文字提示，不承载点击，避免看起来像「禁用项」。 */
@Composable
private fun ComposerMenuNoteRow(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = Spacing.lg, end = Spacing.lg, bottom = Spacing.sm)
    )
}

private val ToolTransportPreference.titleRes: Int
    get() = when (this) {
        ToolTransportPreference.AUTO -> R.string.composer_search_transport_auto
        ToolTransportPreference.LOCAL_FUNCTIONS -> R.string.composer_search_transport_local
        ToolTransportPreference.PROVIDER_NATIVE -> R.string.composer_search_transport_native
    }

private val ToolTransportPreference.descRes: Int
    get() = when (this) {
        ToolTransportPreference.AUTO -> R.string.composer_search_transport_auto_desc
        ToolTransportPreference.LOCAL_FUNCTIONS -> R.string.composer_search_transport_local_desc
        ToolTransportPreference.PROVIDER_NATIVE -> R.string.composer_search_transport_native_desc
    }

private val PerfMode.titleRes: Int
    get() = when (this) {
        PerfMode.FAST -> R.string.perfmode_fast
        PerfMode.GENTLE -> R.string.perfmode_gentle
        PerfMode.SLOW -> R.string.perfmode_slow
    }

private val PerfMode.descRes: Int
    get() = when (this) {
        PerfMode.FAST -> R.string.perfmode_fast_desc
        PerfMode.GENTLE -> R.string.perfmode_gentle_desc
        PerfMode.SLOW -> R.string.perfmode_slow_desc
    }

