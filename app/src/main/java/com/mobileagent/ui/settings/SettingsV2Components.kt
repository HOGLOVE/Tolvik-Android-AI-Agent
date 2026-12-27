package com.mobileagent.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.mobileagent.ui.theme.IconPalette
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize

private val V2TrailingValueMaxWidth = 148.dp

/**
 * 设置页 v2 视觉组件（原型《设置页重设计-v2.html》的 Compose 对应）。
 *
 * 纯展示：所有颜色取 MaterialTheme.colorScheme，不硬编码原型色值；
 * 不含任何配置读写，交互一律通过 onClick / onCheckedChange 回调外抛。
 */

/** 成功 / 状态徽标（原型 .badge-ok / .badge-accent），走主题色而非固定绿。 */
@Composable
internal fun StatusBadge(text: String, accent: Boolean = false) {
    val container = if (accent) MaterialTheme.colorScheme.tertiaryContainer
    else MaterialTheme.colorScheme.secondaryContainer
    val content = if (accent) MaterialTheme.colorScheme.onTertiaryContainer
    else MaterialTheme.colorScheme.onSecondaryContainer
    Surface(shape = RoundedCornerShape(Radius.sm), color = container) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = content,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
        )
    }
}

/** 分组小标题（原型 .group-title）：单独使用，配合 [V2Card] 做「每项一张卡」。 */
@Composable
internal fun V2SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 8.dp, top = 18.dp, bottom = 8.dp)
    )
}

/** 单张圆角卡片容器：用于「每项一张卡」的列表项，卡片间距由调用方控制。 */
@Composable
internal fun V2Card(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    Surface(
        shape = RoundedCornerShape(Radius.md),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(content = content)
    }
}

/** 卡片内条目间的细分隔线：默认对齐带图标 [V2Entry] 的文字起点（16 + 38 + 12 = 66dp）。 */
@Composable
internal fun V2InsetDivider(startIndent: Dp = 66.dp) {
    HorizontalDivider(
        thickness = 0.5.dp,
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.38f),
        modifier = Modifier.padding(start = startIndent, end = Spacing.lg)
    )
}

/**
 * 原型 .group + .group-card：分组标题 + 圆角卡片，卡片内放 [V2Entry] / [V2ClickableRow]。
 */
@Composable
internal fun V2Group(
    title: String,
    note: String? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        V2SectionTitle(title)
        V2Card(content = content)
        if (!note.isNullOrBlank()) {
            Text(
                text = note,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 8.dp, top = 6.dp)
            )
        }
    }
}

/** 原型 .list-item：图标 + 标题 + 副标题 + 右侧值/开关/箭头。 */
@Composable
@OptIn(ExperimentalFoundationApi::class)
internal fun V2Entry(
    icon: ImageVector,
    title: String,
    subtitle: String? = null,
    value: String? = null,
    badge: String? = null,
    badgeAccent: Boolean = false,
    showChevron: Boolean = true,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    valueColor: Color = MaterialTheme.colorScheme.onSurfaceVariant
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(role = Role.Button, onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = Spacing.lg, vertical = Spacing.md),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Surface(
            shape = CircleShape,
            color = IconPalette.container(),
            modifier = Modifier.size(38.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = IconPalette.onContainer(),
                    modifier = Modifier.size(20.dp)
                )
            }
        }
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(start = Spacing.md)
        ) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (badge != null) StatusBadge(text = badge, accent = badgeAccent)
            if (value != null) {
                Text(
                    text = value,
                    style = MaterialTheme.typography.bodySmall,
                    color = valueColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .padding(start = 8.dp)
                        .widthIn(max = V2TrailingValueMaxWidth)
                )
            }
            if (trailing != null) {
                trailing()
            } else if (showChevron) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.outline,
                    modifier = Modifier.padding(start = 4.dp)
                )
            }
        }
    }
}

/** 原型 .list-item 无图标的子项（高级折叠、白名单子项等）。 */
@Composable
@OptIn(ExperimentalFoundationApi::class)
internal fun V2ClickableRow(
    title: String,
    subtitle: String? = null,
    value: String? = null,
    indent: Boolean = false,
    showChevron: Boolean = true,
    onClick: () -> Unit,
    trailing: (@Composable () -> Unit)? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(role = Role.Button, onClick = onClick)
            .padding(start = if (indent) 34.dp else Spacing.lg, end = Spacing.lg, top = Spacing.md, bottom = Spacing.md),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (value != null) {
                Text(
                    text = value,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .padding(start = 8.dp)
                        .widthIn(max = V2TrailingValueMaxWidth)
                )
            }
            if (trailing != null) {
                trailing()
            } else if (showChevron) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.outline,
                    modifier = Modifier.padding(start = 4.dp)
                )
            }
        }
    }
}

/** 原型 .switch 行：标题 + 副标题 + Switch。 */
@Composable
internal fun V2SwitchRow(
    title: String,
    subtitle: String? = null,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    indent: Boolean = false
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = if (indent) 34.dp else Spacing.lg, end = Spacing.lg, top = Spacing.md, bottom = Spacing.md),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge)
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

/**
 * 轻量动作胶囊（描边 chip）：用于「编辑提示词」这类次级动作。
 *
 * 与同一行的 Switch 做权重区分——默认态只有中性描边 + onSurfaceVariant 文字，
 * 不抢主色；[accent] 为真（已有自定义内容）时换主色淡底 + 主色描边 + 主色文字，
 * 让「这一项已被覆盖」在列表里直接可辨，不必点进弹层才知道。
 *
 * 高度用 heightIn(min = 32.dp) 而非固定 height，系统字体放大时不会被裁切。
 */
@Composable
internal fun V2ActionChip(
    icon: ImageVector,
    text: String,
    onClick: () -> Unit,
    accent: Boolean = false
) {
    val cs = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(50)
    val contentColor = if (accent) cs.primary else cs.onSurfaceVariant
    Surface(
        shape = shape,
        color = if (accent) cs.primary.copy(alpha = 0.14f) else Color.Transparent,
        border = BorderStroke(1.dp, if (accent) cs.primary else cs.outlineVariant),
        modifier = Modifier
            .heightIn(min = 32.dp)
            .clip(shape)
            .clickable(role = Role.Button, onClick = onClick)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
            modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.xs)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(14.dp)
            )
            Text(text = text, style = MaterialTheme.typography.labelMedium, color = contentColor)
        }
    }
}

/** 原型 .seg + .chip：三档分段单选（主页工具权限分段、卡片选项等）。 */
@Composable
internal fun V2Segmented(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .selectableGroup()
            .padding(horizontal = Spacing.lg, vertical = Spacing.sm),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        options.forEachIndexed { index, label ->
            val selected = selectedIndex == index
            Surface(
                shape = RoundedCornerShape(Radius.lg),
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier
                    .weight(1f)
                    .height(40.dp)
                    .selectable(selected = selected, role = Role.RadioButton) { onSelect(index) }
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelLarge,
                        color = if (selected) MaterialTheme.colorScheme.onPrimary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

/** 原型 .opt-card：带描述的选项卡片（二选一 / 三选一大卡）。 */
@Composable
@OptIn(ExperimentalFoundationApi::class)
internal fun V2OptionCard(
    title: String,
    description: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(Radius.md),
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(role = Role.RadioButton, onClick = onClick)
    ) {
        Column(modifier = Modifier.padding(Spacing.lg)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
    }
}

/** 原型存储占用占比条：按 (used, color) 比例绘制，纯展示。 */
@Composable
internal fun V2StorageBar(segments: List<Pair<Long, Color>>, total: Long) {
    val used = segments.sumOf { it.first.coerceAtLeast(0L) }
    val denom = maxOf(total, used).coerceAtLeast(1L).toFloat()
    val remain = (denom - used).coerceAtLeast(0f)
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        shape = RoundedCornerShape(Radius.sm),
        modifier = Modifier
            .fillMaxWidth()
            .height(8.dp)
    ) {
        if (total > 0L && used > 0L) {
            Row(
                modifier = Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                segments.forEach { (value, color) ->
                    if (value > 0L) {
                        Surface(
                            color = color,
                            shape = RoundedCornerShape(Radius.sm),
                            modifier = Modifier
                                .weight((value.toFloat() / denom).coerceAtLeast(0.02f))
                                .height(8.dp)
                        ) {}
                    }
                }
                if (remain > 0f) {
                    Spacer(modifier = Modifier.weight(remain / denom))
                }
            }
        }
    }
}

/** 通用空状态组件：圆形图标底 + 一句话提示，用于替代居中裸文字。 */
@Composable
internal fun V2EmptyState(
    icon: ImageVector,
    message: String,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.xl, vertical = Spacing.xxl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Spacing.md)
    ) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.size(56.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(26.dp)
                )
            }
        }
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
