package com.mobileagent.ui.settings.screens

import com.mobileagent.ui.panels.AppAlertDialog
import com.mobileagent.ui.panels.AppDialogConfirmButton
import com.mobileagent.ui.panels.AppDialogDismissButton
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.data.workspace.WorkspaceBinding
import com.mobileagent.data.workspace.canonicalWorkspaceBinding
import com.mobileagent.data.workspace.parseWorkspaceBinding
import com.mobileagent.model.LocalWorkspace
import com.mobileagent.model.StoredWorkspace
import com.mobileagent.model.ThinkingLevel
import com.mobileagent.ui.settings.StatusBadge
import com.mobileagent.ui.settings.V2Card
import com.mobileagent.ui.workspace.buildWorkspaceOptions

// 助手设置页共用的小组件：卡片、行、选择对话框。
//
// 【通用组件 ①】SettingsCard：统一卡片外壳（surfaceContainerLow 底色 + 1dp outlineVariant 描边 + 内部 16.dp padding）。
// - title 可空：传 null 时不渲染标题行，内部内容仍保持同样的间距；
// - content 放在 ColumnScope 中，调用方可直接用 weight/arrangement 等作用域 API；
// - 卡片之间的 12.dp 间距由调用方页面容器的 Arrangement.spacedBy(12.dp) 负责，本组件不管外部间距；
// - modifier 由调用方传入并置于 fillMaxWidth 之前，保留调用方的宽度/边距控制权。
@Composable
internal fun SettingsCard(
    title: String?,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    V2Card(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // 标题统一为 titleMedium + 加粗；title 为 null 时不渲染，避免空白标题占位
            if (title != null) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
            }
            content()
        }
    }
}

// 【UI 重构 ①-兼容】DetailCard 保留旧签名，内部委托给 SettingsCard，
// 现有所有 DetailCard(...) 调用方无需改动即可获得新样式。
@Composable
internal fun DetailCard(title: String, content: @Composable () -> Unit) {
    SettingsCard(title = title) { content() }
}

// 【通用组件 ②】DetailValueRow：可点击配置项行（绑定工作区 / 默认模型 / 思考强度等）。
// - 保持原对外参数名与签名不变（title / value / onClick），调用方零改动；
// - fillMaxWidth + heightIn(min=48.dp) + clickable；左 label=bodyMedium，
//   右 value=bodySmall/onSurfaceVariant + maxLines=1 + Ellipsis；
// - 最右 KeyboardArrowRight；数值与箭头之间留 4.dp，避免长文本贴住图标。
@Composable
internal fun DetailValueRow(title: String, value: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(end = 4.dp)
        )
        Icon(
            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            modifier = Modifier.size(20.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

// 【通用组件 ③】LabeledSlider：上方 Row（label + 右对齐数值）+ 下方原生 M3 Slider。
// - valueText 由调用方给出格式化后的数值文本（如温度用 String.format("%.2f", value)）；
// - onValueChange / onValueChangeFinished 原样透传，不改任何状态/回调/落库语义；
// - steps 与 onValueChangeFinished 保留可空/默认值，兼容现有只传 steps 的调用方；
// - modifier 作用于整个 Column，Slider 用标准圆形 thumb、触控区 ≥48.dp（M3 默认满足，不手写测量）。
@Composable
internal fun LabeledSlider(
    label: String,
    valueText: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    steps: Int = 0,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: (() -> Unit)? = null,
    enabled: Boolean = true,
    badgeText: String? = null,
    badgeAccent: Boolean = false,
    onReset: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (badgeText != null) {
                    StatusBadge(text = badgeText, accent = badgeAccent)
                }
                if (onReset != null) {
                    Text(
                        text = stringResource(R.string.asst_reset),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .clickable(enabled = enabled, onClick = onReset)
                            .padding(horizontal = 4.dp, vertical = 2.dp)
                    )
                }
            }
            Text(
                text = valueText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        // 原生 Slider 默认 thumb 为标准圆、触控目标 ≥48.dp；不手写测量逻辑。
        Slider(
            value = value,
            onValueChange = onValueChange,
            onValueChangeFinished = onValueChangeFinished,
            valueRange = valueRange,
            steps = steps,
            enabled = enabled
        )
    }
}

// 【通用组件 ④】ExpandableMemoryCard：单条记忆卡片（纯通用：text + onDelete，不含任何具体插件名/ID）。
// - 标题：取 text 第一句（按「。」或换行切分，兜底前 40 字符），titleMedium + 加粗 + 单行 Ellipsis；
// - 正文：折叠态最多 3 行 Ellipsis，正文色按大纲用 bodyMedium + onSurfaceVariant；
// - 点击整卡用局部 UI 状态 expanded + animateContentSize 做展开/折叠（不触碰 ViewModel 状态流）；
// - 右上角 MoreVert → DropdownMenu「删除」（error 色 + 删除图标），移除常驻垃圾桶图标。
/** 将记忆拆分为「首句标题」与「剩余正文」，避免折叠态首句在标题与正文重复出现。 */
internal fun splitMemoryPreview(text: String): Pair<String, String> {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return "" to ""
    val nlIdx = trimmed.indexOf('\n')
    val periodIdx = trimmed.indexOf('。')
    val cutIdx = listOf(nlIdx, periodIdx).filter { it >= 0 }.minOrNull()
    if (cutIdx != null) {
        val includeDelimiter = trimmed[cutIdx] == '。'
        val titleEnd = if (includeDelimiter) cutIdx + 1 else cutIdx
        val title = trimmed.substring(0, titleEnd).trim()
        val rest = trimmed.substring(titleEnd).trim()
        if (title.isNotEmpty()) return title to rest
    }
    return if (trimmed.length <= 40) trimmed to "" else trimmed.take(40) to trimmed.drop(40).trim()
}

@Composable
internal fun ExpandableMemoryCard(
    text: String,
    onDelete: () -> Unit,
    dimmed: Boolean = false,
    modifier: Modifier = Modifier
) {
    var expanded by remember { mutableStateOf(false) }
    var menuOpened by remember { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    val (title, rest) = remember(text) { splitMemoryPreview(text) }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .alpha(if (dimmed) 0.6f else 1f)
            .clickable { expanded = !expanded }
            .animateContentSize(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        ),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = if (expanded) Int.MAX_VALUE else 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Box {
                    IconButton(onClick = { menuOpened = true }) {
                        Icon(
                            imageVector = Icons.Outlined.MoreVert,
                            contentDescription = stringResource(R.string.ws_more),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    DropdownMenu(
                        expanded = menuOpened,
                        onDismissRequest = { menuOpened = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.asst_copy)) },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Default.ContentCopy,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            },
                            onClick = {
                                menuOpened = false
                                runCatching { clipboard.setText(AnnotatedString(text)) }
                            }
                        )
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = stringResource(R.string.common_delete),
                                    color = MaterialTheme.colorScheme.error
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Default.Delete,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error
                                )
                            },
                            onClick = {
                                menuOpened = false
                                onDelete()
                            }
                        )
                    }
                }
            }
            if (rest.isNotEmpty()) {
                Text(
                    text = rest,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = if (expanded) Int.MAX_VALUE else 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
internal fun OverrideSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    onReset: (() -> Unit)?
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            StatusBadge(text = subtitle, accent = onReset != null)
            if (onReset != null) {
                Text(
                    text = stringResource(R.string.asst_reset),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .clickable(onClick = onReset)
                        .padding(horizontal = 4.dp, vertical = 2.dp)
                )
            }
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
internal fun workspaceLabel(
    uri: String?,
    workspaces: List<StoredWorkspace>,
    localWorkspaces: List<LocalWorkspace>
): String {
    if (uri == null) return stringResource(R.string.asst_unbound)
    return when (val binding = parseWorkspaceBinding(uri)) {
        WorkspaceBinding.Internal -> stringResource(R.string.workspace_picker_internal)
        is WorkspaceBinding.Local -> localWorkspaces.firstOrNull { it.id == binding.id }?.name
            ?: stringResource(R.string.wspick_binding_missing)
        is WorkspaceBinding.External -> workspaces.firstOrNull { it.uri == binding.uri }?.name
            ?: stringResource(R.string.settings_workspace_external)
    }
}

@Composable
internal fun ThinkingDialog(
    current: String?,
    globalLabel: String,
    onSelect: (String?) -> Unit,
    onDismiss: () -> Unit
) {
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.thinking_picker_title)) },
        text = {
            Column {
                DialogOption(stringResource(R.string.asst_follow_global_model, globalLabel), current == null) { onSelect(null) }
                ThinkingLevel.entries.forEach { level ->
                    DialogOption(stringResource(level.labelRes), current == level.name) { onSelect(level.name) }
                }
            }
        },
        confirmButton = { AppDialogConfirmButton(onClick = onDismiss) { Text(stringResource(R.string.common_close)) } }
    )
}

@Composable
internal fun WorkspaceDialog(
    current: String?,
    workspaces: List<StoredWorkspace>,
    localWorkspaces: List<LocalWorkspace>,
    onSelect: (String?) -> Unit,
    onDismiss: () -> Unit
) {
    val options = buildWorkspaceOptions(
        internalName = stringResource(R.string.workspace_picker_internal),
        locals = localWorkspaces,
        externals = workspaces
    )
    val localOptions = options.filter { it.isLocal }
    val externalOptions = options.filterNot { it.isLocal }
    val selectedBinding = current?.let(::canonicalWorkspaceBinding)
    // 绑定指向已删除的本地工作区时补一行标记，避免「没有任何选中项」的困惑
    val missingLocal = (current?.let(::parseWorkspaceBinding) as? WorkspaceBinding.Local)
        ?.takeIf { binding -> localWorkspaces.none { it.id == binding.id } }

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.asst_bind_workspace)) },
        text = {
            Column {
                DialogOption(stringResource(R.string.asst_unbound), current == null) { onSelect(null) }
                localOptions.forEach { option ->
                    DialogOption(option.name, option.binding == selectedBinding) { onSelect(option.binding) }
                }
                if (missingLocal != null) {
                    DialogOption(stringResource(R.string.wspick_binding_missing), selected = true) {}
                }
                externalOptions.forEach { option ->
                    DialogOption(option.name, option.binding == selectedBinding) { onSelect(option.binding) }
                }
            }
        },
        confirmButton = { AppDialogConfirmButton(onClick = onDismiss) { Text(stringResource(R.string.common_close)) } }
    )
}

@Composable
internal fun DialogOption(text: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyLarge,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f)
        )
        if (selected) {
            Text("✓", color = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
internal fun GlobalThinkingDialog(
    current: ThinkingLevel,
    onSelect: (ThinkingLevel) -> Unit,
    onDismiss: () -> Unit
) {
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.thinking_picker_title)) },
        text = {
            Column {
                ThinkingLevel.entries.forEach { level ->
                    DialogOption(stringResource(level.labelRes), current == level) { onSelect(level) }
                }
            }
        },
        confirmButton = { AppDialogConfirmButton(onClick = onDismiss) { Text(stringResource(R.string.common_close)) } }
    )
}

@Composable
internal fun PersonaNameDialog(
    title: String,
    initialName: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var name by remember(initialName) { mutableStateOf(initialName) }
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(stringResource(R.string.provider_add_name)) },
                singleLine = true
            )
        },
        confirmButton = {
            AppDialogConfirmButton(onClick = { onConfirm(name.trim()) }, enabled = name.isNotBlank()) { Text(stringResource(R.string.asst_create)) }
        },
        dismissButton = { AppDialogDismissButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } }
    )
}
