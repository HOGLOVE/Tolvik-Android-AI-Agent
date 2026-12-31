package com.mobileagent.ui.settings.screens

import com.mobileagent.ui.panels.AppAlertDialog
import com.mobileagent.ui.panels.AppDialogConfirmButton
import com.mobileagent.ui.panels.AppDialogDismissButton
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.mobileagent.R
import com.mobileagent.ui.common.ResponsiveContentFrame
import com.mobileagent.ui.settings.components.LOG_MODULES
import com.mobileagent.ui.settings.components.LogEntryCard
import com.mobileagent.ui.settings.components.logModuleLabel
import com.mobileagent.ui.settings.V2EmptyState
import androidx.compose.ui.unit.dp
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing
import com.mobileagent.util.LogEntry
import kotlinx.coroutines.launch

/** 级别筛选：默认只看错误，可切「警告」或「全部」（错误 + 警告 + 信息）。 */
private enum class LogLevelFilter { ERROR, WARN, ALL }

/**
 * 日志筛选纯函数（从 Composable 抽出，便于 JVM 单测直接覆盖）：
 * [errorsOnly] 为 true 时只保留 ERROR，[warnOnly] 为 true 时只保留 WARN，
 * [module] 为 null 表示全部模块，[query] 为空表示不过滤关键词，否则在 message/tag 上做大小写不敏感匹配。
 */
internal fun filterLogEntries(
    entries: List<LogEntry>,
    errorsOnly: Boolean,
    module: String?,
    warnOnly: Boolean = false,
    query: String = ""
): List<LogEntry> {
    val needle = query.trim()
    return entries.filter { entry ->
        val levelOk = when {
            errorsOnly -> entry.level == "ERROR"
            warnOnly -> entry.level == "WARN"
            else -> true
        }
        val moduleOk = module == null || entry.module == module
        val queryOk = needle.isEmpty() ||
            entry.message.contains(needle, ignoreCase = true) ||
            entry.tag.contains(needle, ignoreCase = true)
        levelOk && moduleOk && queryOk
    }
}

/**
 * 错误日志页：每条日志一张卡片，支持单条复制 / 单条删除；顶栏保留复制全部、分享、全部清空。
 *
 * 顶栏三动作的可用状态仍由整份 [content] 决定（与改造前一致），不为空才可点；
 * 清空与单条删除都先弹确认，避免误触把排障现场删掉。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LogScreen(
    entries: List<LogEntry>,
    content: String,
    onCopy: () -> Unit,
    onCopyEntry: (LogEntry) -> Unit,
    onDeleteEntry: (LogEntry) -> Unit,
    onShare: () -> Unit,
    onClear: () -> Unit,
    onBack: () -> Unit
) {
    var levelFilter by rememberSaveable { mutableStateOf(LogLevelFilter.ERROR) }
    // null = 全部模块
    var moduleFilter by rememberSaveable { mutableStateOf<String?>(null) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var pendingDelete by remember { mutableStateOf<LogEntry?>(null) }
    var showClearConfirm by remember { mutableStateOf(false) }

    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val copiedText = stringResource(R.string.logs_copied)

    val errorCount = remember(entries) { entries.count { it.level == "ERROR" } }
    val warnCount = remember(entries) { entries.count { it.level == "WARN" } }
    val levelEntries = remember(entries, levelFilter) {
        filterLogEntries(
            entries = entries,
            errorsOnly = levelFilter == LogLevelFilter.ERROR,
            module = null,
            warnOnly = levelFilter == LogLevelFilter.WARN,
            query = ""
        )
    }
    val moduleCounts = remember(levelEntries) {
        LOG_MODULES.associateWith { mod -> levelEntries.count { it.module == mod } }
    }
    val visible = remember(entries, levelFilter, moduleFilter, searchQuery) {
        filterLogEntries(
            entries = entries,
            errorsOnly = levelFilter == LogLevelFilter.ERROR,
            module = moduleFilter,
            warnOnly = levelFilter == LogLevelFilter.WARN,
            query = searchQuery
        )
    }
    val hasExtraFilter = moduleFilter != null || searchQuery.isNotBlank()
    val hasLogs = entries.isNotEmpty() || content.isNotBlank()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_logs_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.common_back)
                        )
                    }
                },
                actions = {
                    IconButton(onClick = onCopy, enabled = hasLogs) {
                        Icon(Icons.Default.ContentCopy, contentDescription = stringResource(R.string.logs_copy))
                    }
                    // 分享出去走系统选择器（微信/邮件/文件），排障时把日志带离手机不再靠截图
                    IconButton(onClick = onShare, enabled = hasLogs) {
                        Icon(Icons.Default.Share, contentDescription = stringResource(R.string.logs_share))
                    }
                    IconButton(onClick = { showClearConfirm = true }, enabled = hasLogs) {
                        Icon(Icons.Default.Delete, contentDescription = stringResource(R.string.logs_clear))
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { padding ->
        ResponsiveContentFrame(modifier = Modifier.fillMaxSize().padding(padding)) {
            Column(modifier = Modifier.fillMaxSize()) {
                Text(
                    text = stringResource(R.string.logs_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = Spacing.page, vertical = Spacing.sm)
                )
                // 级别分段：错误 / 全部（对齐 Material3 单选分段按钮，与供应商预设选择同一套视觉）
                Row(
                    modifier = Modifier.padding(horizontal = Spacing.page),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    SingleChoiceSegmentedButtonRow {
                        LogLevelFilter.entries.forEachIndexed { index, filter ->
                            SegmentedButton(
                                selected = levelFilter == filter,
                                onClick = { levelFilter = filter },
                                shape = SegmentedButtonDefaults.itemShape(
                                    index = index,
                                    count = LogLevelFilter.entries.size
                                ),
                                label = {
                                    val count = when (filter) {
                                        LogLevelFilter.ERROR -> errorCount
                                        LogLevelFilter.WARN -> warnCount
                                        LogLevelFilter.ALL -> entries.size
                                    }
                                    val baseLabel = stringResource(
                                        when (filter) {
                                            LogLevelFilter.ERROR -> R.string.logs_level_error
                                            LogLevelFilter.WARN -> R.string.logs_level_warn
                                            LogLevelFilter.ALL -> R.string.logs_level_all
                                        }
                                    )
                                    Text(
                                        text = "$baseLabel ($count)",
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            )
                        }
                    }
                }
                // 关键词搜索：与级别/模块筛选叠加，缩小排障时的逐条翻找范围
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    label = { Text(stringResource(R.string.logs_search)) },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    trailingIcon = {
                        if (searchQuery.isNotEmpty()) {
                            IconButton(onClick = { searchQuery = "" }) {
                                Icon(
                                    Icons.Default.Close,
                                    contentDescription = stringResource(R.string.logs_search_clear)
                                )
                            }
                        }
                    },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Spacing.page, vertical = Spacing.sm)
                )
                // 模块筛选 chips（全部模块 + 8 个模块，横向滚动）
                LazyRow(
                    contentPadding = PaddingValues(horizontal = Spacing.page, vertical = Spacing.sm),
                    horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                ) {
                    item(key = "all") {
                        FilterChip(
                            selected = moduleFilter == null,
                            onClick = { moduleFilter = null },
                            label = { Text("${stringResource(R.string.logs_module_all)} (${levelEntries.size})") }
                        )
                    }
                    items(LOG_MODULES, key = { it }) { module ->
                        val count = moduleCounts[module] ?: 0
                        val modLabel = logModuleLabel(module)
                        FilterChip(
                            selected = moduleFilter == module,
                            onClick = { moduleFilter = if (moduleFilter == module) null else module },
                            label = { Text(if (count > 0) "$modLabel ($count)" else modLabel) }
                        )
                    }
                }
                if (hasExtraFilter) {
                    Surface(
                        shape = RoundedCornerShape(Radius.md),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = Spacing.page, vertical = Spacing.xs)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = Spacing.md, end = Spacing.xs, top = 2.dp, bottom = 2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(R.string.logs_filter_summary, visible.size, levelEntries.size),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(
                                onClick = {
                                    moduleFilter = null
                                    searchQuery = ""
                                }
                            ) {
                                Text(stringResource(R.string.logs_filter_reset))
                            }
                        }
                    }
                }
                if (visible.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .padding(Spacing.page),
                        contentAlignment = Alignment.TopCenter
                    ) {
                        V2EmptyState(
                            icon = Icons.Default.Info,
                            message = stringResource(R.string.logs_empty)
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        contentPadding = PaddingValues(
                            start = Spacing.page,
                            end = Spacing.page,
                            top = Spacing.xs,
                            bottom = Spacing.xl
                        ),
                        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
                    ) {
                        items(visible, key = { it.id }) { entry ->
                            LogEntryCard(
                                entry = entry,
                                onCopy = {
                                    onCopyEntry(entry)
                                    scope.launch { snackbarHostState.showSnackbar(copiedText) }
                                },
                                onDelete = { pendingDelete = entry },
                                modifier = Modifier.animateItem()
                            )
                        }
                    }
                }
            }
        }
    }

    pendingDelete?.let { target ->
        AppAlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.logs_delete_confirm_title)) },
            text = { Text(stringResource(R.string.logs_delete_confirm_message)) },
            confirmButton = {
                AppDialogConfirmButton(
                    onClick = {
                        pendingDelete = null
                        onDeleteEntry(target)
                    }, danger = true) {
                    Text(
                        text = stringResource(R.string.common_delete)
                    )
                }
            },
            dismissButton = {
                AppDialogDismissButton(onClick = { pendingDelete = null }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    if (showClearConfirm) {
        AppAlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text(stringResource(R.string.logs_clear_confirm_title)) },
            text = { Text(stringResource(R.string.logs_clear_confirm_message)) },
            confirmButton = {
                AppDialogConfirmButton(
                    onClick = {
                        showClearConfirm = false
                        onClear()
                    }, danger = true) {
                    Text(
                        text = stringResource(R.string.logs_clear)
                    )
                }
            },
            dismissButton = {
                AppDialogDismissButton(onClick = { showClearConfirm = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }
}
