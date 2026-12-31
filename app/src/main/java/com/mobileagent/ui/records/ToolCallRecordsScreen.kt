package com.mobileagent.ui.records

import com.mobileagent.ui.panels.AppAlertDialog
import com.mobileagent.ui.panels.AppDialogConfirmButton
import com.mobileagent.ui.panels.AppDialogDismissButton
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.data.db.ToolCallRecordRow
import com.mobileagent.data.export.ExportFormat
import com.mobileagent.model.SessionEntity
import com.mobileagent.ui.settings.StatusBadge
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.settings.V2EmptyState
import com.mobileagent.ui.theme.Spacing
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import com.mobileagent.ui.theme.LocalSemanticColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 决策来源 → 文案资源。抽成普通函数，导出分享时（非 Composable 上下文）也能取文案。 */
internal fun toolCallDecisionLabelRes(decision: ToolCallDecision): Int = when (decision) {
    ToolCallDecision.AUTO_ALLOW -> R.string.records_decision_auto_allow
    ToolCallDecision.USER_ALLOW -> R.string.records_decision_user_allow
    ToolCallDecision.SESSION_ALLOW -> R.string.records_decision_session_allow
    ToolCallDecision.USER_DENY -> R.string.records_decision_user_deny
    ToolCallDecision.AUTO_DENY -> R.string.records_decision_auto_deny
    ToolCallDecision.ASK -> R.string.records_decision_ask
    ToolCallDecision.UNKNOWN -> R.string.records_decision_unknown
}

/**
 * 工具调用记录页（设置 → 高级 → 工具调用记录）。
 *
 * 纯展示组件：状态与副作用都在 [ToolCallRecordsViewModel] / 路由层，
 * 这样列表可以脱离数据库直接预览，导出分享也不必在这里拿 Context。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ToolCallRecordsScreen(
    sessions: List<SessionEntity>,
    rows: List<ToolCallRecordRow>,
    totalCount: Int,
    selectedSessionId: Long?,
    onlyFailed: Boolean,
    keyword: String,
    onSessionFilterChange: (Long?) -> Unit,
    onOnlyFailedChange: (Boolean) -> Unit,
    onKeywordChange: (String) -> Unit,
    onClear: () -> Unit,
    onExport: (ToolCallExportFormat) -> Unit,
    onExportSession: (Long, ExportFormat) -> Unit,
    exportingSessionId: Long?,
    exportNotice: String?,
    onClearExportNotice: () -> Unit,
    onCancelExport: () -> Unit,
    onBack: () -> Unit
) {
    var showSessionMenu by remember { mutableStateOf(false) }
    var showExportMenu by remember { mutableStateOf(false) }
    var showClearDialog by remember { mutableStateOf(false) }
    // 记录的时间戳按本地时区展示；SimpleDateFormat 只在主线程用，不必加锁
    val configuration = LocalConfiguration.current
    val timeFormatter = remember(configuration) { SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()) }
    val sessionTitles = remember(sessions) { sessions.associate { it.id to it.title } }
    val selectedTitle = selectedSessionId
        ?.let { id -> sessions.firstOrNull { it.id == id }?.title }
        ?: stringResource(R.string.records_filter_all_sessions)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.records_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.common_back)
                        )
                    }
                },
                actions = {
                    Box {
                        IconButton(
                            onClick = { showExportMenu = true },
                            enabled = rows.isNotEmpty() || selectedSessionId != null
                        ) {
                            Icon(
                                Icons.Default.Share,
                                contentDescription = stringResource(R.string.records_export)
                            )
                        }
                        DropdownMenu(
                            expanded = showExportMenu,
                            onDismissRequest = { showExportMenu = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.records_export_text)) },
                                onClick = {
                                    showExportMenu = false
                                    onExport(ToolCallExportFormat.TEXT)
                                }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.records_export_json)) },
                                onClick = {
                                    showExportMenu = false
                                    onExport(ToolCallExportFormat.JSON)
                                }
                            )
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.records_export_session_md)) },
                                enabled = selectedSessionId != null && exportingSessionId == null,
                                onClick = {
                                    showExportMenu = false
                                    selectedSessionId?.let { onExportSession(it, ExportFormat.MARKDOWN) }
                                }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.records_export_session_json)) },
                                enabled = selectedSessionId != null && exportingSessionId == null,
                                onClick = {
                                    showExportMenu = false
                                    selectedSessionId?.let { onExportSession(it, ExportFormat.JSON) }
                                }
                            )
                        }
                    }
                    IconButton(
                        onClick = { showClearDialog = true },
                        enabled = rows.isNotEmpty()
                    ) {
                        Icon(
                            Icons.Default.Delete,
                            contentDescription = stringResource(R.string.records_clear)
                        )
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            if (exportingSessionId != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Spacing.lg, vertical = Spacing.sm),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = stringResource(R.string.records_export_session_busy),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    TextButton(onClick = onCancelExport) {
                        Text(stringResource(R.string.records_export_session_cancel))
                    }
                }
                HorizontalDivider()
            }
            if (exportNotice != null) {
                ExportNoticeBar(
                    notice = exportNotice,
                    onDismiss = onClearExportNotice
                )
                HorizontalDivider()
            }
            FilterBar(
                sessions = sessions,
                selectedTitle = selectedTitle,
                showSessionMenu = showSessionMenu,
                onShowSessionMenuChange = { showSessionMenu = it },
                onSessionFilterChange = onSessionFilterChange,
                onlyFailed = onlyFailed,
                onOnlyFailedChange = onOnlyFailedChange,
                keyword = keyword,
                onKeywordChange = onKeywordChange,
                shownCount = rows.size,
                totalCount = totalCount
            )
            HorizontalDivider()
            if (rows.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(Spacing.xl),
                    contentAlignment = Alignment.TopCenter
                ) {
                    V2EmptyState(
                        icon = Icons.Default.Info,
                        message = stringResource(R.string.records_empty)
                    )
                }
            } else {
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    items(items = rows, key = { it.call.id }) { row ->
                        ToolCallRecordItem(
                            row = row,
                            sessionTitle = sessionTitles[row.sessionId],
                            timeText = timeFormatter.format(Date(row.call.createdAt))
                        )
                    }
                }
            }
        }
    }

    if (showClearDialog) {
        AppAlertDialog(
            onDismissRequest = { showClearDialog = false },
            title = { Text(stringResource(R.string.records_clear_title)) },
            text = { Text(stringResource(R.string.records_clear_message, rows.size)) },
            confirmButton = {
                AppDialogConfirmButton(
                    onClick = {
                        showClearDialog = false
                        onClear()
                    }, danger = true) { Text(stringResource(R.string.records_clear_confirm)) }
            },
            dismissButton = {
                AppDialogDismissButton(onClick = { showClearDialog = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }
}

@Composable
private fun FilterBar(
    sessions: List<SessionEntity>,
    selectedTitle: String,
    showSessionMenu: Boolean,
    onShowSessionMenuChange: (Boolean) -> Unit,
    onSessionFilterChange: (Long?) -> Unit,
    onlyFailed: Boolean,
    onOnlyFailedChange: (Boolean) -> Unit,
    keyword: String,
    onKeywordChange: (String) -> Unit,
    shownCount: Int,
    totalCount: Int
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.lg, vertical = Spacing.sm)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            Box(modifier = Modifier.weight(1f, fill = false)) {
                OutlinedButton(onClick = { onShowSessionMenuChange(true) }) {
                    Text(
                        text = selectedTitle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    Icon(Icons.Default.ArrowDropDown, contentDescription = null)
                }
                DropdownMenu(
                    expanded = showSessionMenu,
                    onDismissRequest = { onShowSessionMenuChange(false) }
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.records_filter_all_sessions)) },
                        onClick = {
                            onSessionFilterChange(null)
                            onShowSessionMenuChange(false)
                        }
                    )
                    sessions.forEach { session ->
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = session.title,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            },
                            onClick = {
                                onSessionFilterChange(session.id)
                                onShowSessionMenuChange(false)
                            }
                        )
                    }
                }
            }
            FilterChip(
                selected = onlyFailed,
                onClick = { onOnlyFailedChange(!onlyFailed) },
                label = { Text(stringResource(R.string.records_filter_failed)) }
            )
            Text(
                text = stringResource(R.string.records_count, shownCount, totalCount),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1
            )
        }

        OutlinedTextField(
            value = keyword,
            onValueChange = onKeywordChange,
            singleLine = true,
            placeholder = { Text(stringResource(R.string.records_search_hint)) },
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = Spacing.sm)
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ToolCallRecordItem(
    row: ToolCallRecordRow,
    sessionTitle: String?,
    timeText: String
) {
    val call = row.call
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalSemanticColors.current
    val clipboard = LocalClipboardManager.current
    var expanded by remember(call.id) { mutableStateOf(false) }
    val statusBg = if (call.ok) semantic.successContainer else scheme.errorContainer
    val statusFg = if (call.ok) semantic.success else scheme.error
    val borderColor = if (call.ok) scheme.outlineVariant else scheme.error.copy(alpha = 0.4f)

    // 记录卡片化：支持点击展开完整参数与输出，并一键复制排错。
    Column(modifier = Modifier.fillMaxWidth()) {
        Surface(
            shape = RoundedCornerShape(Radius.md),
            color = scheme.surfaceContainerLow,
            border = BorderStroke(1.dp, borderColor),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.lg, vertical = Spacing.xs)
                .clip(RoundedCornerShape(Radius.md))
                .clickable { expanded = !expanded }
        ) {
            Column(modifier = Modifier.padding(Spacing.md)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
                ) {
                    Text(
                        text = call.name,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.SemiBold,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Surface(
                        color = statusBg,
                        contentColor = statusFg,
                        shape = RoundedCornerShape(50)
                    ) {
                        Text(
                            text = stringResource(
                                if (call.ok) R.string.records_item_ok else R.string.records_item_failed
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                        )
                    }
                    Text(
                        text = timeText,
                        style = MaterialTheme.typography.labelSmall,
                        color = scheme.onSurfaceVariant
                    )
                }

                Row(
                    modifier = Modifier.padding(top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                ) {
                    Text(
                        text = stringResource(R.string.records_item_elapsed, call.elapsedMs),
                        style = MaterialTheme.typography.labelSmall,
                        color = scheme.onSurfaceVariant
                    )
                    StatusBadge(
                        text = stringResource(
                            toolCallDecisionLabelRes(ToolCallDecision.from(call.decision))
                        )
                    )
                    if (!sessionTitle.isNullOrBlank()) {
                        Text(
                            text = sessionTitle,
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                    }
                }

                Text(
                    text = stringResource(
                        R.string.records_item_args,
                        if (expanded) call.argsJson.take(2_000) else truncateToolCallSummary(call.argsJson)
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = if (expanded) FontFamily.Monospace else FontFamily.Default,
                    maxLines = if (expanded) Int.MAX_VALUE else 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = Spacing.sm)
                )
                Text(
                    text = stringResource(
                        R.string.records_item_result,
                        if (expanded) call.resultText.take(3_000) else truncateToolCallSummary(call.resultText)
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = if (expanded) FontFamily.Monospace else FontFamily.Default,
                    color = if (call.ok) scheme.onSurfaceVariant else scheme.error,
                    maxLines = if (expanded) Int.MAX_VALUE else 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp)
                )

                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = stringResource(
                            if (expanded) R.string.records_item_collapse_hint
                            else R.string.records_item_expand_hint
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = scheme.primary
                    )
                    if (expanded) {
                        TextButton(onClick = {
                            val detail = "[${call.name}] ($timeText, ${call.elapsedMs}ms)\nARGS:\n${call.argsJson}\n\nRESULT:\n${call.resultText}"
                            clipboard.setText(AnnotatedString(detail))
                        }) {
                            Text(stringResource(R.string.records_item_copy))
                        }
                    }
                }
            }
        }
    }
}

/**
 * 会话导出的结果提示条。[notice] 来自 ViewModel：成功时是已经本地化好的
 * `done:<条数>`；失败用固定协议前缀，这里统一映射成界面文案，避免把内部错误码显示给用户。
 */
@Composable
private fun ExportNoticeBar(notice: String, onDismiss: () -> Unit) {
    val text = when {
        notice == "session-not-found" -> stringResource(
            R.string.records_export_session_failed,
            stringResource(R.string.chat_unknown_error)
        )
        notice == "cancelled" -> stringResource(R.string.records_export_session_cancelled)
        notice == "open-output-failed" -> stringResource(
            R.string.records_export_session_failed,
            stringResource(R.string.chat_unknown_error)
        )
        notice.startsWith("error:") -> stringResource(
            R.string.records_export_session_failed,
            notice.removePrefix("error:")
        )
        notice.startsWith("done:") -> stringResource(
            R.string.records_export_session_done,
            notice.removePrefix("done:").toIntOrNull() ?: 0
        )
        else -> notice
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.lg, vertical = Spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(text = text, style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_close)) }
    }
}
