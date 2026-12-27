package com.mobileagent.ui.terminal

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mobileagent.R
import com.mobileagent.data.linux.TerminalSession
import com.mobileagent.ui.theme.LocalSemanticColors
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing

/**
 * 终端页：多标签常驻会话（状态点 + 关闭 + 新建）、输出区（运行中显示块光标）、
 * 键栏（历史 ↑↓ / 中断 / 清屏）与输入行。命令在会话里执行，cd 与环境变量都会保留。
 */

// 终端页的子组件：会话标签、环境行、输出区、快捷按键。
@Composable
internal fun TerminalSessionTabs(
    sessions: List<TerminalSession>,
    activeId: Long?,
    onSelectSession: (Long) -> Unit,
    onCloseSession: (Long) -> Unit,
    onNewSession: () -> Unit
) {
Row(
    modifier = Modifier
        .fillMaxWidth()
        .horizontalScroll(rememberScrollState())
        .padding(horizontal = Spacing.sm, vertical = Spacing.xs),
    horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
    verticalAlignment = Alignment.CenterVertically
) {
    sessions.forEach { session ->
        androidx.compose.runtime.key(session.id) {
            // 生命周期感知收集：终端页在后台时不必跟着每个 token 重组
            val ui by session.state.collectAsStateWithLifecycle()
            SessionTab(
                name = stringResource(R.string.term_tab_name, session.index),
                alive = ui.alive,
                running = ui.running,
                selected = session.id == activeId,
                onClick = { onSelectSession(session.id) },
                onClose = { onCloseSession(session.id) }
            )
        }
    }
    IconButton(onClick = onNewSession) {
        Icon(Icons.Default.Add, contentDescription = stringResource(R.string.term_tab_new))
    }
}
}

@Composable
internal fun TerminalEnvRow(
    linuxReady: Boolean,
    ptyReady: Boolean,
    cwd: String?
) {
Row(
    modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.md),
    verticalAlignment = Alignment.CenterVertically
) {
    Text(
        text = if (linuxReady) {
            stringResource(R.string.term_env_linux_ready)
        } else {
            stringResource(R.string.term_env_linux_missing)
        },
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    if (linuxReady) {
        Text(
            text = stringResource(
                if (ptyReady) R.string.term_pty_ready else R.string.term_pty_missing
            ),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            modifier = Modifier.padding(start = Spacing.sm)
        )
    }
    cwd?.takeIf { it.isNotBlank() }?.let { path ->
        Text(
            text = stringResource(R.string.term_cwd, path),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary,
            maxLines = 1,
            modifier = Modifier.padding(start = Spacing.sm)
        )
    }
}
}

@Composable
internal fun ColumnScope.TerminalOutput(
    state: LazyListState,
    lines: List<String>,
    lineBaseId: Long = 0L,
    fontScale: Float,
    running: Boolean
) {
LazyColumn(
    state = state,
    modifier = Modifier
        .weight(1f)
        .fillMaxWidth()
        .padding(horizontal = Spacing.sm, vertical = Spacing.xs)
) {
    if (lines.isEmpty()) {
        item {
            Text(
                text = stringResource(R.string.term_input_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
    itemsIndexed(lines, key = { idx, _ -> lineBaseId + idx }) { _, line ->
        Text(
            text = line,
            fontFamily = FontFamily.Monospace,
            fontSize = fontScale.sp,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
    if (running) {
        item(key = "cursor") {
            Box(
                modifier = Modifier
                    .padding(vertical = 2.dp)
                    .size(width = 10.dp, height = fontScale.dp + 4.dp)
                    .background(MaterialTheme.colorScheme.primary)
            )
        }
    }
}
}

@Composable
internal fun TerminalKeys(
    onHistoryStep: (Boolean) -> Unit,
    onInterrupt: () -> Unit,
    onClear: () -> Unit
) {
Row(
    modifier = Modifier
        .fillMaxWidth()
        .horizontalScroll(rememberScrollState())
        .padding(horizontal = Spacing.sm),
    horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
) {
    KeyChip("↑ ${stringResource(R.string.term_key_prev)}") { onHistoryStep(true) }
    KeyChip("↓ ${stringResource(R.string.term_key_next)}") { onHistoryStep(false) }
    KeyChip(stringResource(R.string.term_key_interrupt)) { onInterrupt() }
    KeyChip(stringResource(R.string.term_key_clear)) { onClear() }
}
}

@Composable
internal fun SessionTab(
    name: String,
    alive: Boolean,
    running: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
    onClose: () -> Unit
) {
    val semanticColors = LocalSemanticColors.current
    val dot = when {
        !alive -> MaterialTheme.colorScheme.outline
        running -> semanticColors.warning
        else -> semanticColors.success
    }

    Surface(
        shape = RoundedCornerShape(Radius.lg),
        color = if (selected) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
        },
        modifier = Modifier.clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(start = Spacing.sm, end = Spacing.xs, top = Spacing.xs, bottom = Spacing.xs),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(modifier = Modifier.size(8.dp).background(dot, CircleShape))
            Text(
                text = name,
                style = MaterialTheme.typography.labelLarge,
                color = if (selected) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                maxLines = 1,
                modifier = Modifier.padding(start = Spacing.xs)
            )
            IconButton(onClick = onClose, modifier = Modifier.size(24.dp)) {
                Icon(
                    Icons.Default.Close,
                    contentDescription = stringResource(R.string.term_tab_close),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(14.dp)
                )
            }
        }
    }
}

@Composable
internal fun KeyChip(label: String, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(Radius.sm),
        color = MaterialTheme.colorScheme.surface,
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.clickable(onClick = onClick)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = Spacing.sm, vertical = 6.dp)
        )
    }
}
