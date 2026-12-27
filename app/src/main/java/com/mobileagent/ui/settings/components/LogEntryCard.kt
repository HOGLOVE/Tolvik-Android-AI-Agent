package com.mobileagent.ui.settings.components

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.ui.theme.LocalSemanticColors
import com.mobileagent.ui.theme.Motion
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing
import com.mobileagent.util.LogEntry
import com.mobileagent.util.LogModule

/** 折叠时最多展示几行正文（堆栈默认只露第一行，避免一屏只有一条）。 */
private const val COLLAPSED_LINES = 3

/** 单条消息超过这个字符数也认为值得展开（单行超长文本同样会被 3 行截断）。 */
private const val EXPAND_CHARS = 160

/** 单条消息是否需要「展开 / 收起」按钮：超 3 行或超 160 字符（抽成纯函数便于单测）。 */
internal fun canExpandMessage(message: String): Boolean {
    val lineCount = message.count { it == '\n' } + 1
    return lineCount > COLLAPSED_LINES || message.length > EXPAND_CHARS
}

/** 模块筛选 chips 的顺序（与 [LogModule] 的目录名一一对应）。 */
internal val LOG_MODULES: List<String> = LogModule.entries.map { it.dir }

/** 模块目录名 → 本地化标签；未知模块原样显示。 */
@Composable
internal fun logModuleLabel(module: String): String = when (module) {
    LogModule.AGENT.dir -> stringResource(R.string.logs_module_agent)
    LogModule.CHAT.dir -> stringResource(R.string.logs_module_chat)
    LogModule.NET.dir -> stringResource(R.string.logs_module_net)
    LogModule.PLUGIN.dir -> stringResource(R.string.logs_module_plugin)
    LogModule.MEMORY.dir -> stringResource(R.string.logs_module_memory)
    LogModule.DATA.dir -> stringResource(R.string.logs_module_data)
    LogModule.UI.dir -> stringResource(R.string.logs_module_ui)
    LogModule.SYSTEM.dir -> stringResource(R.string.logs_module_system)
    else -> module
}

/** 级别对应的容器色 / 内容色：错误语义只落在徽标上，不整屏染红。 */
@Composable
private fun levelBadgeColors(level: String): Pair<Color, Color> {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalSemanticColors.current
    return when (level) {
        "ERROR" -> scheme.errorContainer to scheme.onErrorContainer
        "WARN" -> semantic.warningContainer to semantic.onWarningContainer
        "INFO" -> scheme.secondaryContainer to scheme.onSecondaryContainer
        "TRACE" -> semantic.infoContainer to semantic.onInfoContainer
        else -> scheme.surfaceVariant to scheme.onSurfaceVariant
    }
}

@Composable
private fun LevelBadge(level: String) {
    val (container, content) = levelBadgeColors(level)
    Surface(color = container, contentColor = content, shape = RoundedCornerShape(Radius.sm)) {
        Text(
            text = level.ifBlank { "?" },
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = Spacing.sm, vertical = 2.dp)
        )
    }
}

/**
 * 单条日志卡片：头行（级别徽标 + 等宽时间 + 复制 / 删除），次行（模块 · tag），正文（默认 3 行）。
 *
 * 堆栈等长内容可展开/收起；展开用 [animateContentSize] 走 [Motion.normal]，不引入装饰动画。
 */
@Composable
fun LogEntryCard(
    entry: LogEntry,
    onCopy: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier
) {
    var expanded by rememberSaveable(entry.id) { mutableStateOf(false) }
    val canExpand = remember(entry.message) { canExpandMessage(entry.message) }

    Surface(
        shape = RoundedCornerShape(Radius.md),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .animateContentSize(tween(Motion.normal))
                .padding(horizontal = Spacing.md, vertical = Spacing.sm)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                LevelBadge(entry.level)
                Spacer(Modifier.width(Spacing.sm))
                Text(
                    text = entry.time.ifBlank { entry.date },
                    style = MaterialTheme.typography.labelMedium,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.weight(1f))
                IconButton(onClick = onCopy) {
                    Icon(
                        imageVector = Icons.Default.ContentCopy,
                        contentDescription = stringResource(R.string.logs_entry_copy),
                        modifier = Modifier.size(18.dp)
                    )
                }
                IconButton(onClick = onDelete) {
                    Icon(
                        imageVector = Icons.Default.Delete,
                        contentDescription = stringResource(R.string.logs_entry_delete),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
            Text(
                text = "${logModuleLabel(entry.module)} · ${entry.tag}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(Spacing.xs))
            Text(
                text = entry.message.ifBlank { "—" },
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = if (expanded) Int.MAX_VALUE else COLLAPSED_LINES,
                overflow = TextOverflow.Ellipsis
            )
            if (canExpand) {
                TextButton(onClick = { expanded = !expanded }) {
                    Icon(
                        imageVector = if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(Spacing.xs))
                    Text(
                        text = stringResource(
                            if (expanded) R.string.logs_entry_collapse else R.string.logs_entry_expand
                        ),
                        style = MaterialTheme.typography.labelLarge
                    )
                }
            }
        }
    }
}
