package com.mobileagent.ui.settings.screens

import com.mobileagent.ui.panels.AppAlertDialog
import com.mobileagent.ui.panels.AppDialogConfirmButton
import com.mobileagent.ui.panels.AppDialogDismissButton
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import com.mobileagent.ui.common.ResponsiveContentFrame
import com.mobileagent.R
import com.mobileagent.data.stats.StatsRange
import com.mobileagent.data.stats.TokenStats
import com.mobileagent.model.TokenStatEntity
import com.mobileagent.ui.settings.TokenStatsUi
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.settings.V2EmptyState
import com.mobileagent.ui.theme.Spacing
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale


@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TokenStatsScreen(
    stats: TokenStatsUi,
    onSelectRange: (StatsRange) -> Unit,
    onPrevPage: () -> Unit,
    onNextPage: () -> Unit,
    onClear: () -> Unit,
    onBack: () -> Unit,
    onOpenPriceSettings: () -> Unit = {},
    onDeleteRecord: (Long) -> Unit = {},
    onDeleteRange: () -> Unit = {},
    /** 按供应商分组删除（参数为分组键，见 TokenStats.providerKey）。 */
    onDeleteProviderGroup: (String) -> Unit = {},
    /** 按模型分组删除（参数为分组显示名，空模型名需在 VM 侧反查回空串）。 */
    onDeleteModelGroup: (String) -> Unit = {},
    /** 彻底清零（含历史累计存档）。 */
    onClearAll: () -> Unit = {},
    /** 导出当前范围明细为 CSV。 */
    onExportCsv: () -> Unit = {}
) {
    var confirmClear by remember { mutableStateOf(false) }
    var confirmRangeDelete by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<TokenStatEntity?>(null) }
    /** 待确认的分组删除：维度 + 分组行，确认后按维度分发到对应回调。 */
    var pendingGroupDelete by remember { mutableStateOf<GroupDeleteTarget?>(null) }
    var filterProvider by remember { mutableStateOf<String?>(null) }
    var filterModel by remember { mutableStateOf<String?>(null) }
    var onlyFailed by remember { mutableStateOf(false) }
    val configuration = LocalConfiguration.current
    val timeFormat = remember(configuration) { SimpleDateFormat("MM/dd HH:mm", Locale.getDefault()) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.stats_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                },
                actions = {
                    IconButton(onClick = onExportCsv, enabled = stats.rows.isNotEmpty()) {
                        Icon(
                            androidx.compose.material.icons.Icons.Default.Share,
                            contentDescription = stringResource(R.string.stats_export_csv)
                        )
                    }
                    IconButton(onClick = { confirmClear = true }) {
                        Icon(Icons.Default.Delete, contentDescription = stringResource(R.string.stats_clear))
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
            PriceEntry(
                inputPricePerM = stats.inputPricePerM,
                outputPricePerM = stats.outputPricePerM,
                onClick = onOpenPriceSettings
            )

            RangeRow(current = stats.range, onSelect = onSelectRange)

            val summary = stats.summary
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.md, vertical = Spacing.sm),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                StatCard(
                    title = stringResource(R.string.stats_total),
                    value = TokenStats.formatTokens(summary.totalTokens),
                    modifier = Modifier.weight(1f)
                )
                StatCard(
                    title = stringResource(R.string.stats_requests),
                    value = summary.requests.toString(),
                    modifier = Modifier.weight(1f)
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.md),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                val cost = stats.estimatedCost
                val costText = if (cost != null) TokenStats.formatCost(cost) else "—"
                val costSubtitle = if (cost != null) {
                    stringResource(
                        R.string.stats2_price_summary,
                        TokenStats.formatCost(stats.inputPricePerM),
                        TokenStats.formatCost(stats.outputPricePerM)
                    )
                } else {
                    stringResource(R.string.stats2_cost_set_hint)
                }
                StatCard(
                    title = stringResource(R.string.stats2_cost),
                    value = costText,
                    subtitle = costSubtitle,
                    modifier = Modifier.weight(1f)
                )
                val cacheSubtitleParts = buildList {
                    if (summary.cachedTokens > 0) {
                        add(stringResource(R.string.stats_cache_used, TokenStats.formatTokens(summary.cachedTokens)))
                    }
                    if (summary.cacheCreationTokens > 0) {
                        add(stringResource(R.string.stats_cache_created, TokenStats.formatTokens(summary.cacheCreationTokens)))
                    }
                    if (summary.warmPromptTokens > 0 || summary.coldPromptTokens > 0) {
                        add(
                            stringResource(
                                R.string.stats_cache_warm_cold,
                                TokenStats.formatRate(summary.warmCacheHitRate),
                                TokenStats.formatRate(summary.coldCacheHitRate)
                            )
                        )
                    }
                }
                StatCard(
                    title = stringResource(R.string.stats_cache_rate),
                    value = TokenStats.formatRate(summary.cacheHitRate),
                    subtitle = if (cacheSubtitleParts.isNotEmpty()) {
                        cacheSubtitleParts.joinToString(" · ")
                    } else {
                        stringResource(R.string.stats_no_usage)
                    },
                    modifier = Modifier.weight(1f)
                )
            }

            com.mobileagent.agent.PrefixCacheWatcher.lastBreakDiagnostic?.let { diag ->
                Text(
                    text = stringResource(R.string.stats_cache_break_diag, diag),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.xs)
                )
            }

            if (summary.requests == 0) {
                V2EmptyState(
                    icon = Icons.Default.Info,
                    message = stringResource(R.string.stats_empty)
                )
                return@Column
            }

            SectionTitle(stringResource(R.string.stats_trend))
            Surface(
                shape = RoundedCornerShape(Radius.md),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.md)
            ) {
                Column(modifier = Modifier.padding(Spacing.md)) {
                    TrendChart(points = stats.series)
                    Legend()
                }
            }

            if (stats.providers.isNotEmpty()) {
                SectionTitle(stringResource(R.string.stats_by_provider))
                stats.providers.forEach { group ->
                    GroupRow(
                        group = group,
                        showRate = true,
                        selected = filterProvider == group.key,
                        onDelete = { pendingGroupDelete = GroupDeleteTarget(GroupDimension.PROVIDER, group) },
                        onClick = { filterProvider = if (filterProvider == group.key) null else group.key }
                    )
                }
            }

            if (stats.models.isNotEmpty()) {
                SectionTitle(stringResource(R.string.stats_by_model))
                stats.models.forEach { group ->
                    GroupRow(
                        group = group,
                        showRate = true,
                        selected = filterModel == group.key,
                        onDelete = { pendingGroupDelete = GroupDeleteTarget(GroupDimension.MODEL, group) },
                        onClick = { filterModel = if (filterModel == group.key) null else group.key }
                    )
                }
            }

            SectionTitleWithAction(
                text = stringResource(R.string.stats_records),
                actionContentDescription = stringResource(R.string.stats_delete_range),
                onAction = { confirmRangeDelete = true }
            )
            val hasFilter = filterProvider != null || filterModel != null || onlyFailed
            val unknownModelLabel = stringResource(R.string.stats_group_unknown_model)
            var filterPageIndex by androidx.compose.runtime.saveable.rememberSaveable(
                filterProvider, filterModel, onlyFailed, stats.range.name
            ) { androidx.compose.runtime.mutableIntStateOf(0) }
            val filteredRows = remember(stats.rows, hasFilter, filterProvider, filterModel, onlyFailed, unknownModelLabel) {
                if (!hasFilter) {
                    emptyList()
                } else {
                    stats.rows.filter { r ->
                        val matchProv = filterProvider == null || r.providerName.ifBlank { r.providerId } == filterProvider
                        val matchModel = filterModel == null || r.model.ifBlank { unknownModelLabel } == filterModel
                        val matchFail = !onlyFailed || !r.ok || r.retries > 0
                        matchProv && matchModel && matchFail
                    }
                }
            }
            val filterMaxPage = ((filteredRows.size - 1).coerceAtLeast(0)) / TokenStats.PAGE_SIZE
            val safeFilterPage = filterPageIndex.coerceIn(0, filterMaxPage)
            val shownRecords = remember(hasFilter, stats.records, filteredRows, safeFilterPage) {
                if (!hasFilter) {
                    stats.records
                } else {
                    val start = safeFilterPage * TokenStats.PAGE_SIZE
                    filteredRows.drop(start).take(TokenStats.PAGE_SIZE)
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.md, vertical = Spacing.xs),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                verticalAlignment = Alignment.CenterVertically
            ) {
                FilterChip(
                    selected = onlyFailed,
                    onClick = { onlyFailed = !onlyFailed },
                    label = {
                        Text(
                            stringResource(
                                if (onlyFailed) R.string.stats_only_failed_active else R.string.stats_only_failed
                            )
                        )
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.errorContainer,
                        selectedLabelColor = MaterialTheme.colorScheme.onErrorContainer
                    )
                )
            }
            if (hasFilter) {
                val activeCriteria = buildList {
                    filterProvider?.let { add(it) }
                    filterModel?.let { add(it) }
                    if (onlyFailed) add(stringResource(R.string.stats_only_failed))
                }.joinToString(" · ")
                Surface(
                    shape = RoundedCornerShape(Radius.md),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Spacing.md, vertical = Spacing.xs)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = Spacing.md, end = Spacing.xs, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.stats_active_filter_banner, activeCriteria, filteredRows.size),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(
                            onClick = {
                                filterProvider = null
                                filterModel = null
                                onlyFailed = false
                            }
                        ) {
                            Text(stringResource(R.string.stats_active_filter_clear_all))
                        }
                    }
                }
            }
            Surface(
                shape = RoundedCornerShape(Radius.md),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.md)
            ) {
                Column(modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.xs)) {
                    if (shownRecords.isEmpty()) {
                        Text(
                            text = stringResource(R.string.stats_no_records),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = Spacing.sm)
                        )
                    }
                    shownRecords.forEach { record ->
                        androidx.compose.runtime.key(record.id) {
                            RecordRow(
                                record = record,
                                timeFormat = timeFormat,
                                onDelete = { pendingDelete = record }
                            )
                        }
                    }
                }
            }

            if (!hasFilter) {
                Pager(
                    pageIndex = stats.pageIndex,
                    totalRecords = stats.totalRecords,
                    onPrev = onPrevPage,
                    onNext = onNextPage
                )
            } else {
                Pager(
                    pageIndex = safeFilterPage,
                    totalRecords = filteredRows.size,
                    onPrev = { filterPageIndex = (safeFilterPage - 1).coerceAtLeast(0) },
                    onNext = { filterPageIndex = (safeFilterPage + 1).coerceAtMost(filterMaxPage) }
                )
            }
        }
        }
    }

    val pending = pendingDelete
    if (pending != null) {
        AppAlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.common_delete)) },
            text = {
                Text(
                    stringResource(
                        R.string.stats3_delete_desc,
                        timeFormat.format(Date(pending.createdAt)),
                        pending.model
                    )
                )
            },
            confirmButton = {
                AppDialogConfirmButton(
                    onClick = {
                        pendingDelete = null
                        onDeleteRecord(pending.id)
                    }, danger = true) { Text(stringResource(R.string.common_delete)) }
            },
            dismissButton = {
                AppDialogDismissButton(onClick = { pendingDelete = null }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    if (confirmClear) {
        AppAlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text(stringResource(R.string.stats_clear)) },
            text = {
                Text(
                    stringResource(R.string.stats3_clear_desc, stats.totalRecords) +
                        stringResource(R.string.stats_wipe_history_note)
                )
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    AppDialogConfirmButton(
                        onClick = {
                            confirmClear = false
                            onClearAll()
                        }, danger = true) { Text(stringResource(R.string.stats_wipe_all)) }
                    AppDialogConfirmButton(
                        onClick = {
                            confirmClear = false
                            onClear()
                        }, danger = true) { Text(stringResource(R.string.settings_clear)) }
                }
            },
            dismissButton = { AppDialogDismissButton(onClick = { confirmClear = false }) { Text(stringResource(R.string.common_cancel)) } }
        )
    }

    // 按分组删除：二次确认，正文给出分组名与该分组的条数/调用量
    val groupTarget = pendingGroupDelete
    if (groupTarget != null) {
        AppAlertDialog(
            onDismissRequest = { pendingGroupDelete = null },
            title = { Text(stringResource(R.string.stats3_group_delete_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.stats3_group_delete_desc,
                        groupTarget.group.key,
                        groupTarget.group.calls
                    )
                )
            },
            confirmButton = {
                AppDialogConfirmButton(
                    onClick = {
                        pendingGroupDelete = null
                        when (groupTarget.dimension) {
                            GroupDimension.PROVIDER -> onDeleteProviderGroup(groupTarget.group.key)
                            GroupDimension.MODEL -> onDeleteModelGroup(groupTarget.group.key)
                        }
                    }, danger = true) { Text(stringResource(R.string.common_delete)) }
            },
            dismissButton = {
                AppDialogDismissButton(onClick = { pendingGroupDelete = null }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    // 按当前范围删除：二次确认，正文里的范围名与条数都跟着当前筛选走
    if (confirmRangeDelete) {
        AppAlertDialog(
            onDismissRequest = { confirmRangeDelete = false },
            title = { Text(stringResource(R.string.stats_delete_range)) },
            text = {
                Text(
                    stringResource(
                        R.string.stats3_delete_range_desc,
                        stringResource(stats.range.labelRes),
                        stats.totalRecords
                    )
                )
            },
            confirmButton = {
                AppDialogConfirmButton(
                    onClick = {
                        confirmRangeDelete = false
                        onDeleteRange()
                    }, danger = true) { Text(stringResource(R.string.common_delete)) }
            },
            dismissButton = {
                AppDialogDismissButton(onClick = { confirmRangeDelete = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }
}

@Composable
fun TokenPriceDialog(    inputPrice: Double,
    outputPrice: Double,
    onConfirm: (Double, Double) -> Unit,
    onDismiss: () -> Unit
) {
    var inputText by rememberSaveable(inputPrice) { mutableStateOf(if (inputPrice > 0) inputPrice.toString() else "") }
    var outputText by rememberSaveable(outputPrice) { mutableStateOf(if (outputPrice > 0) outputPrice.toString() else "") }
    val parsedInput = if (inputText.isBlank()) 0.0 else inputText.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }
    val parsedOutput = if (outputText.isBlank()) 0.0 else outputText.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }
    val inputError = inputText.isNotBlank() && parsedInput == null
    val outputError = outputText.isNotBlank() && parsedOutput == null

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.stats2_price_settings)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = inputText,
                    onValueChange = { raw ->
                        val filtered = raw.filter { ch -> ch.isDigit() || ch == '.' }
                        if (filtered.count { it == '.' } <= 1) inputText = filtered
                    },
                    label = { Text(stringResource(R.string.price_input_label)) },
                    isError = inputError,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = outputText,
                    onValueChange = { raw ->
                        val filtered = raw.filter { ch -> ch.isDigit() || ch == '.' }
                        if (filtered.count { it == '.' } <= 1) outputText = filtered
                    },
                    label = { Text(stringResource(R.string.price_output_label)) },
                    isError = outputError,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            AppDialogConfirmButton(
                enabled = !inputError && !outputError,
                onClick = {
                    onConfirm(parsedInput ?: 0.0, parsedOutput ?: 0.0)
                }
            ) { Text(stringResource(R.string.provider_save)) }
        },
        dismissButton = { AppDialogDismissButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } }
    )
}
