package com.mobileagent.ui.workspace

import com.mobileagent.ui.panels.AppAlertDialog
import com.mobileagent.ui.panels.AppDialogConfirmButton
import com.mobileagent.ui.panels.AppDialogDismissButton
import com.mobileagent.ui.settings.V2Card

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import com.mobileagent.ui.theme.Radius
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.mobileagent.R
import com.mobileagent.data.workspace.RestoreAction
import com.mobileagent.data.workspace.WorkspaceSnapshots
import com.mobileagent.ui.theme.Spacing
import java.util.Locale

/**
 * 工作区快照历史与恢复（任务回放与回滚 P3）。
 *
 * 页面结构：
 * - 列表（新 → 旧）：时间、描述（工具 · 变更类型 · 路径）、文件数、大小；
 * - 点一条展开详情：涉及文件（最多 [SnapshotSummary.DETAIL_FILE_LIMIT] 个）+ diff 预览；
 * - 恢复：二次确认，明确写出「当前工作区文件将被快照内容覆盖」以及本次动作是
 *   删除 / 重建 / 覆盖哪一种；
 * - 删除：二次确认，只移除历史记录、不动工作区文件。
 *
 * 快照来自 [WorkspaceSnapshots]：一条记录对应**一次写工具调用**（单文件），
 * 所以「文件数」实际恒为 1；摘要函数按多文件设计，将来若改成整工作区快照不必改这里。
 */

/**
 * 路由入口（`snapshot_history`）：自己持有 [SnapshotHistoryViewModel]，
 * 页面内所有副作用都在 ViewModel 里，Composable 只负责渲染。
 */
@Composable
fun SnapshotHistoryRoute(
    onBack: () -> Unit,
    vm: SnapshotHistoryViewModel = viewModel()
) {
    val state by vm.state.collectAsStateWithLifecycle()
    SnapshotHistoryContent(
        state = state,
        onRestore = { entry -> vm.restore(entry.id) },
        onDelete = { entry -> vm.delete(entry.id) },
        onClear = vm::clearHistory,
        onRefresh = vm::refresh,
        onDismissMessage = vm::consumeMessage,
        onBack = onBack
    )
}

/**
 * 兼容入口：工作区页「改动历史」（`workspace_history`）仍用这套无状态签名，
 * 内部直接复用 [SnapshotHistoryContent]，两个入口不再各写一套 UI。
 * 该入口没有单条删除（历史清空走右上角），刷新由外部负责。
 */
@Composable
fun SnapshotHistoryScreen(
    entries: List<WorkspaceSnapshots.Entry>,
    activeWorkspaceName: String,
    message: String?,
    onRollback: (WorkspaceSnapshots.Entry) -> Unit,
    onClear: () -> Unit,
    onBack: () -> Unit
) {
    SnapshotHistoryContent(
        state = SnapshotHistoryUiState(
            loading = false,
            entries = entries,
            activeWorkspaceName = activeWorkspaceName,
            message = message
        ),
        onRestore = onRollback,
        onDelete = null,
        onClear = onClear,
        onRefresh = null,
        onDismissMessage = {},
        onBack = onBack
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SnapshotHistoryContent(
    state: SnapshotHistoryUiState,
    onRestore: (WorkspaceSnapshots.Entry) -> Unit,
    onDelete: ((WorkspaceSnapshots.Entry) -> Unit)?,
    onClear: (() -> Unit)?,
    onRefresh: (() -> Unit)?,
    onDismissMessage: () -> Unit,
    onBack: () -> Unit
) {
    var expandedId by rememberSaveable { mutableStateOf<Long?>(null) }
    var restoreTarget by remember { mutableStateOf<WorkspaceSnapshots.Entry?>(null) }
    var deleteTarget by remember { mutableStateOf<WorkspaceSnapshots.Entry?>(null) }
    var clearConfirm by remember { mutableStateOf(false) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var onlyCurrentWorkspace by rememberSaveable { mutableStateOf(false) }
    val snackbar = remember { SnackbarHostState() }
    // 纯函数拿不到 Context，语言只能在这里判定一次；系统语言变了会重建 Activity
    val lang = remember { if (Locale.getDefault().language.startsWith("zh")) SummaryLang.ZH else SummaryLang.EN }
    // 相对时间按「本次列表快照」算：每次重组都取 now 会让「3 分钟前」在滚动时抖动
    val now = remember(state.entries) { System.currentTimeMillis() }

    LaunchedEffect(state.message) {
        val text = state.message ?: return@LaunchedEffect
        snackbar.showSnackbar(text)
        onDismissMessage()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.snapui_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.common_back)
                        )
                    }
                },
                actions = {
                    if (onRefresh != null) {
                        IconButton(onClick = onRefresh, enabled = !state.loading) {
                            Icon(
                                Icons.Filled.Refresh,
                                contentDescription = stringResource(R.string.snapui_refresh)
                            )
                        }
                    }
                    if (onClear != null && state.entries.isNotEmpty()) {
                        TextButton(onClick = { clearConfirm = true }) {
                            Text(stringResource(R.string.snapui_clear))
                        }
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbar) }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            Text(
                text = stringResource(R.string.snapui_subtitle, WorkspaceSnapshots.MAX_ENTRIES),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = Spacing.page, vertical = 8.dp)
            )
            when {
                state.loading -> LoadingState()
                state.error != null -> ErrorState(state.error, onRefresh)
                state.isEmpty -> EmptyState()
                else -> {
                    val reversedEntries = remember(state.entries) { state.entries.reversed() }
                    val filteredEntries = remember(
                        reversedEntries,
                        searchQuery,
                        onlyCurrentWorkspace,
                        state.activeWorkspaceName
                    ) {
                        val q = searchQuery.trim().lowercase()
                        reversedEntries.filter { entry ->
                            val wsOk = !onlyCurrentWorkspace || entry.workspaceName == state.activeWorkspaceName
                            val qOk = q.isEmpty() ||
                                entry.path.lowercase().contains(q) ||
                                entry.toolName.lowercase().contains(q)
                            wsOk && qOk
                        }
                    }
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        placeholder = { Text(stringResource(R.string.snapui_search_hint)) },
                        singleLine = true,
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Default.Search,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                        },
                        trailingIcon = if (searchQuery.isNotEmpty()) {
                            {
                                IconButton(onClick = { searchQuery = "" }) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = stringResource(R.string.snapui_search_clear),
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        } else null,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = Spacing.lg)
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = Spacing.lg, vertical = Spacing.xs),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        FilterChip(
                            selected = onlyCurrentWorkspace,
                            onClick = { onlyCurrentWorkspace = !onlyCurrentWorkspace },
                            label = { Text(stringResource(R.string.snapui_filter_current_ws)) }
                        )
                        Text(
                            text = stringResource(
                                R.string.snapui_count_badge,
                                filteredEntries.size,
                                reversedEntries.size
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (filteredEntries.isEmpty()) {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = stringResource(R.string.snapui_filter_empty),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    } else {
                        LazyColumn(modifier = Modifier.fillMaxSize()) {
                            // 队列内部是旧 → 新；用户点进来是为了撤销「刚才那一步」，所以反过来展示
                            items(filteredEntries, key = { it.id }) { entry ->
                                SnapshotRow(
                                    entry = entry,
                                    lang = lang,
                                    now = now,
                                    expanded = expandedId == entry.id,
                                    busy = state.busyId == entry.id,
                                    sameWorkspace = state.activeWorkspaceName == entry.workspaceName,
                                    canDelete = onDelete != null,
                                    onToggle = {
                                        expandedId = if (expandedId == entry.id) null else entry.id
                                    },
                                    onRestore = { restoreTarget = entry },
                                    onDelete = { deleteTarget = entry }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    restoreTarget?.let { target ->
        val action = RestoreAction.of(target.before, target.after)
        AppAlertDialog(
            onDismissRequest = { restoreTarget = null },
            title = { Text(stringResource(R.string.snapui_restore_title)) },
            text = {
                Column {
                    Text(stringResource(R.string.snapui_restore_body))
                    Text(
                        text = when (action) {
                            RestoreAction.DELETE_FILE ->
                                stringResource(R.string.snapui_restore_hint_delete, target.path)
                            RestoreAction.RECREATE_FILE ->
                                stringResource(R.string.snapui_restore_hint_recreate, target.path)
                            RestoreAction.OVERWRITE_FILE ->
                                stringResource(R.string.snapui_restore_hint_overwrite, target.path)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
            },
            confirmButton = {
                AppDialogConfirmButton(onClick = {
                    restoreTarget = null
                    onRestore(target)
                }) {
                    Text(stringResource(R.string.snapui_restore))
                }
            },
            dismissButton = {
                AppDialogDismissButton(onClick = { restoreTarget = null }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    deleteTarget?.let { target ->
        val delete = onDelete
        if (delete != null) {
            AppAlertDialog(
                onDismissRequest = { deleteTarget = null },
                title = { Text(stringResource(R.string.snapui_delete_title)) },
                text = {
                    Column {
                        Text(SnapshotSummary.truncateDetailLine(target.path))
                        Text(
                            text = stringResource(R.string.snapui_delete_body),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp)
                        )
                    }
                },
                confirmButton = {
                    AppDialogConfirmButton(onClick = {
                        deleteTarget = null
                        delete(target)
                    }, danger = true) {
                        Text(stringResource(R.string.snapui_delete))
                    }
                },
                dismissButton = {
                    AppDialogDismissButton(onClick = { deleteTarget = null }) {
                        Text(stringResource(R.string.common_cancel))
                    }
                }
            )
        }
    }

    val clear = onClear
    if (clearConfirm && clear != null) {
        AppAlertDialog(
            onDismissRequest = { clearConfirm = false },
            title = { Text(stringResource(R.string.snapui_clear_title)) },
            text = { Text(stringResource(R.string.snapui_clear_body)) },
            confirmButton = {
                AppDialogConfirmButton(onClick = {
                    clearConfirm = false
                    clear()
                }, danger = true) {
                    Text(stringResource(R.string.snapui_clear))
                }
            },
            dismissButton = {
                AppDialogDismissButton(onClick = { clearConfirm = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }
}

@Composable
private fun SnapshotRow(
    entry: WorkspaceSnapshots.Entry,
    lang: SummaryLang,
    now: Long,
    expanded: Boolean,
    busy: Boolean,
    sameWorkspace: Boolean,
    canDelete: Boolean,
    onToggle: () -> Unit,
    onRestore: () -> Unit,
    onDelete: () -> Unit
) {
    V2Card(
        modifier = Modifier
            .padding(horizontal = Spacing.lg, vertical = Spacing.sm)
            .clickable(onClick = onToggle)
    ) {
        Column(modifier = Modifier.padding(Spacing.lg)) {
            val changeAction = remember(entry.id) { RestoreAction.of(entry.before, entry.after) }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
                modifier = Modifier.fillMaxWidth()
            ) {
                SnapshotChangeBadge(action = changeAction)
                Text(
                    text = SnapshotSummary.summaryLine(entry.toolName, entry.path, entry.before, entry.after, lang),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = SnapshotSummary.formatRelativeTime(entry.createdAt, now, lang),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = " · " + stringResource(
                        R.string.snapui_meta,
                        // 一条记录 = 一次写工具调用 = 一个文件
                        SnapshotSummary.fileCountSummary(1, lang),
                        SnapshotSummary.formatSize(SnapshotSummary.sizeBytes(entry.before, entry.after))
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (!sameWorkspace) {
                Text(
                    text = stringResource(R.string.snapui_badge, entry.workspaceName),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            if (expanded) {
                HorizontalDivider(modifier = Modifier.padding(vertical = Spacing.sm))
                Text(
                    text = stringResource(R.string.snapui_detail_files),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                val files = remember(entry.id) {
                    SnapshotSummary.detailLines(listOf(entry.path))
                }
                files.lines.forEach { line ->
                    Text(
                        text = line,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace
                    )
                }
                if (files.hiddenCount > 0) {
                    Text(
                        text = stringResource(R.string.snapui_detail_more, files.hiddenCount),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                // lint 误报：value 已在 producer lambda 内赋值（被 withContext/if-else 包裹时检测器漏判）。
                @Suppress("ProduceStateDoesNotAssignValue")
                val preview by androidx.compose.runtime.produceState<DetailLines?>(
                    initialValue = null,
                    key1 = entry.id
                ) {
                    value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                        SnapshotSummary.diffPreview(entry.diff())
                    }
                }
                val diffPreview = preview
                if (diffPreview != null && diffPreview.lines.isNotEmpty()) {
                    Text(
                        text = stringResource(R.string.snapui_detail_diff),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = Spacing.sm)
                    )
                    Surface(
                        shape = RoundedCornerShape(Radius.sm),
                        color = MaterialTheme.colorScheme.surfaceContainerLowest,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = Spacing.xs)
                    ) {
                        Column(
                            modifier = Modifier
                                .horizontalScroll(rememberScrollState())
                                .padding(vertical = 4.dp)
                        ) {
                            diffPreview.lines.forEach { line ->
                                val (lineBg, lineFg) = when {
                                    line.startsWith("@@") -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f) to MaterialTheme.colorScheme.primary
                                    line.startsWith("+") -> MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.4f) to MaterialTheme.colorScheme.onTertiaryContainer
                                    line.startsWith("-") -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.4f) to MaterialTheme.colorScheme.onErrorContainer
                                    else -> MaterialTheme.colorScheme.surfaceContainerLowest to MaterialTheme.colorScheme.onSurfaceVariant
                                }
                                Text(
                                    text = line,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = lineFg,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(lineBg)
                                        .padding(horizontal = Spacing.sm, vertical = 1.dp)
                                )
                            }
                        }
                    }
                    if (diffPreview.hiddenCount > 0) {
                        Text(
                            text = stringResource(R.string.snapui_detail_more, diffPreview.hiddenCount),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                TextButton(onClick = onRestore, enabled = sameWorkspace && !busy) {
                    Text(stringResource(R.string.snapui_restore))
                }
                if (canDelete) {
                    TextButton(onClick = onDelete, enabled = !busy) {
                        Text(
                            text = stringResource(R.string.snapui_delete),
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
                Spacer(modifier = Modifier.weight(1f))
                Text(
                    text = stringResource(
                        if (expanded) R.string.snapui_collapse else R.string.snapui_expand
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}

@Composable
private fun LoadingState() {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator()
            Text(
                text = stringResource(R.string.snapui_loading),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 12.dp)
            )
        }
    }
}

@Composable
private fun ErrorState(error: String, onRefresh: (() -> Unit)?) {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(horizontal = 24.dp)
        ) {
            Text(
                text = error,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error
            )
            if (onRefresh != null) {
                TextButton(onClick = onRefresh) {
                    Text(stringResource(R.string.snapui_retry))
                }
            }
        }
    }
}

@Composable
private fun EmptyState() {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(horizontal = 24.dp)
        ) {
            Text(
                text = stringResource(R.string.snapui_empty_title),
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                text = stringResource(R.string.snapui_empty_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp)
            )
        }
    }
}

@Composable
private fun SnapshotChangeBadge(action: RestoreAction) {
    val (labelRes, container, content) = when (action) {
        RestoreAction.DELETE_FILE -> Triple(
            R.string.snapui_change_created,
            MaterialTheme.colorScheme.tertiaryContainer,
            MaterialTheme.colorScheme.onTertiaryContainer
        )
        RestoreAction.RECREATE_FILE -> Triple(
            R.string.snapui_change_deleted,
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer
        )
        RestoreAction.OVERWRITE_FILE -> Triple(
            R.string.snapui_change_modified,
            MaterialTheme.colorScheme.secondaryContainer,
            MaterialTheme.colorScheme.onSecondaryContainer
        )
    }
    Surface(shape = RoundedCornerShape(Radius.sm), color = container) {
        Text(
            text = stringResource(labelRes),
            style = MaterialTheme.typography.labelSmall,
            color = content,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
}
